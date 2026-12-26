# model_training/train_nail_roi.py
"""Train a lightweight 1-stage Nail ROI binary mask segmenter (MobileNetV2 UNet)
using LabelMe polygon JSON annotations, strictly aligned to a zero-overlap
classification split CSV (e.g. datasets/all_nail_data_v2.csv).

Outputs:
- <output_dir>/nail_roi_v1.tflite  (FP16, input 192x192 RGB in [-1, 1], output 192x192x1 mask prob)
- <output_dir>/nail_roi_v1.keras   (best validation IoU checkpoint)
- <output_dir>/nail_roi_v1_metrics.json
"""
import argparse
import csv
import hashlib
import json
import os
import random
import time
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw, ImageEnhance
from scipy import ndimage

os.environ.setdefault("TF_CPP_MIN_LOG_LEVEL", "2")
import tensorflow as tf
from tensorflow import keras
from tensorflow.keras import layers

IMAGE_EXTS = {".jpg", ".jpeg", ".png", ".bmp", ".webp"}


def unique_filename(source_name: str, img_file: Path) -> str:
    digest = hashlib.sha1(str(img_file).encode("utf-8")).hexdigest()[:8]
    return f"{source_name}_{digest}_{img_file.stem}.jpg"


def letterbox_image(img: Image.Image, size: int, fill) -> tuple[Image.Image, dict]:
    w, h = img.size
    scale = size / max(1, max(w, h))
    new_w = max(1, min(size, int(round(w * scale))))
    new_h = max(1, min(size, int(round(h * scale))))
    resample = Image.BILINEAR if img.mode == "RGB" else Image.NEAREST
    resized = img.resize((new_w, new_h), resample)
    canvas = Image.new(img.mode, (size, size), fill)
    off_x = (size - new_w) // 2
    off_y = (size - new_h) // 2
    canvas.paste(resized, (off_x, off_y))
    meta = {"orig_w": w, "orig_h": h, "new_w": new_w, "new_h": new_h, "off_x": off_x, "off_y": off_y, "scale": scale}
    return canvas, meta


def build_polygon_mask(json_path: Path, size_wh: tuple[int, int]) -> Image.Image | None:
    if not json_path.exists():
        return None
    try:
        data = json.loads(json_path.read_text(encoding="utf-8"))
        mask = Image.new("L", size_wh, 0)
        draw = ImageDraw.Draw(mask)
        drew_any = False
        for shape in data.get("shapes", []):
            pts = shape.get("points", [])
            if len(pts) >= 3:
                poly = [(float(p[0]), float(p[1])) for p in pts if len(p) >= 2]
                if len(poly) >= 3:
                    draw.polygon(poly, fill=255)
                    drew_any = True
        return mask if drew_any else None
    except Exception:
        return None


def collect_aligned_samples(datasets_root: Path, split_csv: Path, source_name: str, img_size: int):
    """Map split CSV filenames back to original (full image, polygon JSON) pairs without leakage."""
    split_by_name = {}
    with open(split_csv, newline="", encoding="utf-8") as f:
        for row in csv.DictReader(f):
            split_by_name[row["filename"]] = row["split"]

    src_images = datasets_root / source_name / "images"
    splits = {"train": [], "validation": [], "test": []}
    missing_json = 0
    matched = 0
    for img_file in sorted(src_images.rglob("*")):
        if not img_file.is_file() or img_file.suffix.lower() not in IMAGE_EXTS:
            continue
        # Match relative path form used by preprocess_nail_data.py
        key = unique_filename(source_name, img_file)
        sp = split_by_name.get(key)
        if sp not in splits:
            # Try absolute path fallback in case preprocess saw absolute paths
            key_abs = unique_filename(source_name, img_file.resolve())
            sp = split_by_name.get(key_abs)
        if sp not in splits:
            continue
        json_path = img_file.with_suffix(".json")
        if not json_path.exists():
            missing_json += 1
            continue
        splits[sp].append((img_file, json_path))
        matched += 1

    print(f"[DATA] Matched {matched} paired (image, polygon JSON) samples from {source_name} (missing_json={missing_json})")
    for sp, items in splits.items():
        print(f"  {sp:10s}: {len(items)}")
    return splits


def load_arrays(pairs: list, img_size: int):
    xs, ys, metas, raw_paths = [], [], [], []
    for img_file, json_path in pairs:
        try:
            with Image.open(img_file) as im:
                rgb = im.convert("RGB")
                mask = build_polygon_mask(json_path, rgb.size)
                if mask is None:
                    continue
                lb_img, meta = letterbox_image(rgb, img_size, (128, 128, 128))
                lb_mask, _ = letterbox_image(mask, img_size, 0)
                x = np.asarray(lb_img, dtype=np.float32)
                y = (np.asarray(lb_mask, dtype=np.float32) >= 127.5).astype(np.float32)[..., None]
                if y.sum() < 16.0:
                    continue
                xs.append(x)
                ys.append(y)
                metas.append(meta)
                raw_paths.append(str(img_file))
        except Exception as e:
            print(f"[WARN] Skipped {img_file}: {e}")
    return np.stack(xs), np.stack(ys), metas, raw_paths


def augment_pair(img_u8: np.ndarray, mask_f: np.ndarray, rng: np.random.Generator):
    img = Image.fromarray(img_u8)
    mask = Image.fromarray((mask_f[..., 0] * 255).astype(np.uint8), mode="L")
    size = img.size[0]

    # Geometry (applied identically to image and mask)
    if rng.random() < 0.5:
        img = img.transpose(Image.FLIP_LEFT_RIGHT)
        mask = mask.transpose(Image.FLIP_LEFT_RIGHT)

    angle = float(rng.uniform(-18.0, 18.0))
    scale = float(rng.uniform(0.85, 1.15))
    tx = float(rng.uniform(-0.08, 0.08) * size)
    ty = float(rng.uniform(-0.08, 0.08) * size)

    # Rotate around center then mild affine zoom/shift
    if abs(angle) > 0.5:
        img = img.rotate(angle, resample=Image.BILINEAR, fillcolor=(128, 128, 128))
        mask = mask.rotate(angle, resample=Image.NEAREST, fillcolor=0)

    if abs(scale - 1.0) > 0.02 or abs(tx) > 1.0 or abs(ty) > 1.0:
        cx, cy = size * 0.5, size * 0.5
        a = 1.0 / scale
        e = 1.0 / scale
        c = cx - a * cx - tx
        f = cy - e * cy - ty
        coeffs = (a, 0.0, c, 0.0, e, f)
        img = img.transform((size, size), Image.AFFINE, coeffs, resample=Image.BILINEAR, fillcolor=(128, 128, 128))
        mask = mask.transform((size, size), Image.AFFINE, coeffs, resample=Image.NEAREST, fillcolor=0)

    # Photometric jitter (image only)
    img = ImageEnhance.Brightness(img).enhance(float(rng.uniform(0.75, 1.25)))
    img = ImageEnhance.Contrast(img).enhance(float(rng.uniform(0.78, 1.22)))
    img = ImageEnhance.Color(img).enhance(float(rng.uniform(0.80, 1.20)))

    x = np.asarray(img, dtype=np.float32) / 127.5 - 1.0
    # Slight RGB white-balance gain jitter
    gains = rng.uniform(0.92, 1.08, size=(1, 1, 3)).astype(np.float32)
    x = np.clip((x + 1.0) * gains - 1.0, -1.0, 1.0)
    y = (np.asarray(mask, dtype=np.float32) >= 127.5).astype(np.float32)[..., None]
    return x, y


def make_train_generator(x_raw_u8: np.ndarray, y_f: np.ndarray, batch_size: int, seed: int):
    rng = np.random.default_rng(seed)
    n = len(x_raw_u8)
    while True:
        idx = rng.permutation(n)
        for start in range(0, n, batch_size):
            batch_idx = idx[start:start + batch_size]
            bx = np.empty((len(batch_idx),) + x_raw_u8.shape[1:], dtype=np.float32)
            by = np.empty((len(batch_idx),) + y_f.shape[1:], dtype=np.float32)
            for k, i in enumerate(batch_idx):
                bx[k], by[k] = augment_pair(x_raw_u8[i], y_f[i], rng)
            yield bx, by


def dice_coef(y_true, y_pred, smooth=1.0):
    y_true_f = tf.reshape(tf.cast(y_true, tf.float32), [tf.shape(y_true)[0], -1])
    y_pred_f = tf.reshape(tf.cast(y_pred, tf.float32), [tf.shape(y_pred)[0], -1])
    inter = tf.reduce_sum(y_true_f * y_pred_f, axis=1)
    denom = tf.reduce_sum(y_true_f, axis=1) + tf.reduce_sum(y_pred_f, axis=1)
    return tf.reduce_mean((2.0 * inter + smooth) / (denom + smooth))


def iou_metric(y_true, y_pred, smooth=1.0):
    y_true_f = tf.reshape(tf.cast(y_true, tf.float32), [tf.shape(y_true)[0], -1])
    y_pred_bin = tf.cast(y_pred >= 0.5, tf.float32)
    y_pred_f = tf.reshape(y_pred_bin, [tf.shape(y_pred)[0], -1])
    inter = tf.reduce_sum(y_true_f * y_pred_f, axis=1)
    union = tf.reduce_sum(y_true_f, axis=1) + tf.reduce_sum(y_pred_f, axis=1) - inter
    return tf.reduce_mean((inter + smooth) / (union + smooth))


def bce_dice_loss(y_true, y_pred):
    bce = tf.reduce_mean(keras.losses.binary_crossentropy(y_true, y_pred))
    return 0.5 * bce + 0.5 * (1.0 - dice_coef(y_true, y_pred))


def conv_block(x, filters: int, name: str):
    x = layers.Conv2D(filters, 3, padding="same", use_bias=False, name=f"{name}_c1")(x)
    x = layers.BatchNormalization(name=f"{name}_bn1")(x)
    x = layers.ReLU(name=f"{name}_r1")(x)
    x = layers.Conv2D(filters, 3, padding="same", use_bias=False, name=f"{name}_c2")(x)
    x = layers.BatchNormalization(name=f"{name}_bn2")(x)
    x = layers.ReLU(name=f"{name}_r2")(x)
    return x


def build_mnv2_unet(img_size: int = 192, alpha: float = 0.5):
    inputs = keras.Input(shape=(img_size, img_size, 3), name="image")
    encoder = keras.applications.MobileNetV2(
        input_tensor=inputs,
        alpha=alpha,
        include_top=False,
        weights="imagenet",
    )
    skip_names = [
        "block_1_expand_relu",   # 96x96
        "block_3_expand_relu",   # 48x48
        "block_6_expand_relu",   # 24x24
        "block_13_expand_relu",  # 12x12
    ]
    skips = [encoder.get_layer(n).output for n in skip_names]
    x = encoder.get_layer("out_relu").output  # 6x6

    dec_filters = [128, 96, 64, 32]
    for idx, (skip, ch) in enumerate(zip(reversed(skips), dec_filters)):
        x = layers.UpSampling2D(size=2, interpolation="bilinear", name=f"up_{idx}")(x)
        x = layers.Concatenate(name=f"cat_{idx}")([x, skip])
        x = conv_block(x, ch, name=f"dec_{idx}")

    x = layers.UpSampling2D(size=2, interpolation="bilinear", name="up_out")(x)
    x = conv_block(x, 24, name="dec_out")
    outputs = layers.Conv2D(1, 1, activation="sigmoid", name="mask")(x)
    model = keras.Model(inputs=inputs, outputs=outputs, name="nail_roi_mnv2_unet")
    return model, encoder


def mask_to_largest_bbox(prob_map: np.ndarray, threshold: float = 0.5):
    binary = prob_map >= threshold
    if binary.sum() == 0:
        return None, 0.0
    labeled, num_feat = ndimage.label(binary)
    if num_feat == 0:
        return None, 0.0
    sizes = ndimage.sum(binary, labeled, range(1, num_feat + 1))
    best_id = int(np.argmax(sizes)) + 1
    comp = labeled == best_id
    area_ratio = float(comp.mean())
    ys, xs = np.where(comp)
    return (int(xs.min()), int(ys.min()), int(xs.max()) + 1, int(ys.max()) + 1), area_ratio


def bbox_iou(a, b) -> float:
    if a is None or b is None:
        return 0.0
    x0 = max(a[0], b[0])
    y0 = max(a[1], b[1])
    x1 = min(a[2], b[2])
    y1 = min(a[3], b[3])
    inter = max(0, x1 - x0) * max(0, y1 - y0)
    area_a = max(0, a[2] - a[0]) * max(0, a[3] - a[1])
    area_b = max(0, b[2] - b[0]) * max(0, b[3] - b[1])
    union = area_a + area_b - inter
    return float(inter / union) if union > 0 else 0.0


def evaluate_predictions(y_true: np.ndarray, y_pred: np.ndarray, threshold: float = 0.5) -> dict:
    ious, dices, bbox_ious = [], [], []
    fallbacks = 0
    for gt, pr in zip(y_true[..., 0], y_pred[..., 0]):
        gt_b = gt >= 0.5
        pr_b = pr >= threshold
        inter = np.logical_and(gt_b, pr_b).sum()
        union = np.logical_or(gt_b, pr_b).sum()
        denom = gt_b.sum() + pr_b.sum()
        ious.append(float(inter / union) if union > 0 else 1.0)
        dices.append(float(2 * inter / denom) if denom > 0 else 1.0)

        gt_box, _ = mask_to_largest_bbox(gt, 0.5)
        pr_box, area_ratio = mask_to_largest_bbox(pr, threshold)
        if pr_box is None or area_ratio < 0.03 or area_ratio > 0.95:
            fallbacks += 1
        bbox_ious.append(bbox_iou(gt_box, pr_box))

    return {
        "samples": int(len(y_true)),
        "mean_pixel_iou": round(float(np.mean(ious)), 4),
        "median_pixel_iou": round(float(np.median(ious)), 4),
        "mean_dice": round(float(np.mean(dices)), 4),
        "mean_bbox_iou": round(float(np.mean(bbox_ious)), 4),
        "bbox_iou_ge_0_7": round(float(np.mean(np.array(bbox_ious) >= 0.7)), 4),
        "fallback_count": int(fallbacks),
        "fallback_rate": round(float(fallbacks / max(1, len(y_true))), 4),
    }


def export_fp16_tflite(model: keras.Model, out_path: Path, x_sample: np.ndarray):
    converter = tf.lite.TFLiteConverter.from_keras_model(model)
    converter.optimizations = [tf.lite.Optimize.DEFAULT]
    converter.target_spec.supported_types = [tf.float16]
    tflite_bytes = converter.convert()
    out_path.write_bytes(tflite_bytes)

    interp = tf.lite.Interpreter(model_path=str(out_path))
    interp.allocate_tensors()
    in_det = interp.get_input_details()[0]
    out_det = interp.get_output_details()[0]

    n_chk = min(30, len(x_sample))
    keras_preds = model.predict(x_sample[:n_chk], verbose=0)
    diffs = []
    t0 = time.perf_counter()
    for i in range(n_chk):
        interp.set_tensor(in_det["index"], x_sample[i:i + 1].astype(np.float32))
        interp.invoke()
        out = interp.get_tensor(out_det["index"])[0]
        diffs.append(float(np.max(np.abs(out - keras_preds[i]))))
    elapsed_ms = (time.perf_counter() - t0) * 1000.0 / max(1, n_chk)
    return {
        "tflite_bytes": int(len(tflite_bytes)),
        "max_abs_diff": round(float(max(diffs)), 5),
        "cpu_ms_per_image": round(float(elapsed_ms), 2),
        "input_shape": [int(v) for v in in_det["shape"]],
        "output_shape": [int(v) for v in out_det["shape"]],
    }


def main():
    parser = argparse.ArgumentParser(description="Train lightweight Nail ROI mask segmenter")
    parser.add_argument("--datasets-root", type=str, default="datasets")
    parser.add_argument("--split-csv", type=str, default="datasets/all_nail_data_v2.csv")
    parser.add_argument("--source-name", type=str, default="kattab_segmented")
    parser.add_argument("--output-dir", type=str, default="datasets/candidates")
    parser.add_argument("--model-name", type=str, default="nail_roi_v1")
    parser.add_argument("--img-size", type=int, default=192)
    parser.add_argument("--alpha", type=float, default=0.5)
    parser.add_argument("--stage1-epochs", type=int, default=5)
    parser.add_argument("--epochs", type=int, default=16)
    parser.add_argument("--batch-size", type=int, default=16)
    parser.add_argument("--seed", type=int, default=42)
    args = parser.parse_args()

    random.seed(args.seed)
    np.random.seed(args.seed)
    tf.keras.utils.set_random_seed(args.seed)

    root = Path(__file__).resolve().parent.parent
    datasets_root = root / args.datasets_root if not Path(args.datasets_root).is_absolute() else Path(args.datasets_root)
    split_csv = root / args.split_csv if not Path(args.split_csv).is_absolute() else Path(args.split_csv)
    out_dir = root / args.output_dir if not Path(args.output_dir).is_absolute() else Path(args.output_dir)
    out_dir.mkdir(parents=True, exist_ok=True)

    splits = collect_aligned_samples(datasets_root, split_csv, args.source_name, args.img_size)
    if not splits["train"] or not splits["validation"] or not splits["test"]:
        raise SystemExit("Aligned split samples are missing!")

    t0 = time.perf_counter()
    x_tr_raw, y_tr, _, _ = load_arrays(splits["train"], args.img_size)
    x_val_raw, y_val, _, _ = load_arrays(splits["validation"], args.img_size)
    x_te_raw, y_te, _, _ = load_arrays(splits["test"], args.img_size)
    print(f"[LOAD] Loaded arrays in {time.perf_counter()-t0:.1f}s: train={x_tr_raw.shape}, val={x_val_raw.shape}, test={x_te_raw.shape}")

    x_tr_u8 = np.clip(x_tr_raw, 0, 255).astype(np.uint8)
    x_val = x_val_raw / 127.5 - 1.0
    x_te = x_te_raw / 127.5 - 1.0

    model, encoder = build_mnv2_unet(img_size=args.img_size, alpha=args.alpha)
    best_keras = out_dir / f"{args.model_name}.keras"
    ckpt = keras.callbacks.ModelCheckpoint(
        filepath=str(best_keras),
        monitor="val_iou_metric",
        mode="max",
        save_best_only=True,
        verbose=1,
    )

    steps_per_epoch = max(1, (len(x_tr_u8) + args.batch_size - 1) // args.batch_size)
    train_gen = make_train_generator(x_tr_u8, y_tr, args.batch_size, args.seed)

    # Stage 1: train decoder with frozen MobileNetV2 encoder
    print(f"\n[STAGE 1] Frozen encoder ({args.stage1_epochs} epochs, {steps_per_epoch} steps/epoch)...", flush=True)
    for layer in encoder.layers:
        layer.trainable = False
    model.compile(
        optimizer=keras.optimizers.Adam(1e-3),
        loss=bce_dice_loss,
        metrics=[iou_metric, dice_coef],
    )
    model.fit(
        train_gen,
        steps_per_epoch=steps_per_epoch,
        validation_data=(x_val, y_val),
        epochs=args.stage1_epochs,
        callbacks=[ckpt],
        verbose=2,
    )

    # Stage 2: fine-tune upper encoder blocks with BatchNorm frozen
    print(f"\n[STAGE 2] Fine-tuning encoder (BN frozen, max {args.epochs} epochs)...", flush=True)
    n_enc = len(encoder.layers)
    cutoff = int(n_enc * 0.45)
    for i, layer in enumerate(encoder.layers):
        if i >= cutoff and not isinstance(layer, layers.BatchNormalization):
            layer.trainable = True
        else:
            layer.trainable = False

    lr_sched = keras.optimizers.schedules.CosineDecay(
        initial_learning_rate=3e-4,
        decay_steps=max(1, args.epochs * steps_per_epoch),
        alpha=0.01,
    )
    model.compile(
        optimizer=keras.optimizers.Adam(lr_sched),
        loss=bce_dice_loss,
        metrics=[iou_metric, dice_coef],
    )
    es = keras.callbacks.EarlyStopping(monitor="val_iou_metric", mode="max", patience=5, restore_best_weights=True)
    model.fit(
        train_gen,
        steps_per_epoch=steps_per_epoch,
        validation_data=(x_val, y_val),
        epochs=args.epochs,
        callbacks=[ckpt, es],
        verbose=2,
    )

    best_model = keras.models.load_model(
        str(best_keras),
        custom_objects={"bce_dice_loss": bce_dice_loss, "iou_metric": iou_metric, "dice_coef": dice_coef},
    )

    val_pred = best_model.predict(x_val, batch_size=args.batch_size, verbose=0)
    te_pred = best_model.predict(x_te, batch_size=args.batch_size, verbose=0)
    val_metrics = evaluate_predictions(y_val, val_pred)
    test_metrics = evaluate_predictions(y_te, te_pred)
    print(f"\n[EVAL] Val : {val_metrics}")
    print(f"[EVAL] Test: {test_metrics}")

    tflite_path = out_dir / f"{args.model_name}.tflite"
    export_info = export_fp16_tflite(best_model, tflite_path, x_te)
    print(f"[EXPORT] {tflite_path}: {export_info}")

    meta = {
        "model": tflite_path.name,
        "img_size": args.img_size,
        "alpha": args.alpha,
        "resize_mode": "LETTERBOX",
        "norm_mode": "MINUS_ONE_TO_ONE",
        "mask_threshold": 0.5,
        "bbox_margin": 0.12,
        "min_area_ratio": 0.03,
        "max_area_ratio": 0.95,
        "split_csv": str(split_csv.relative_to(root)) if split_csv.is_relative_to(root) else str(split_csv),
        "val_metrics": val_metrics,
        "test_metrics": test_metrics,
        "tflite_export": export_info,
    }
    meta_path = out_dir / f"{args.model_name}_metrics.json"
    meta_path.write_text(json.dumps(meta, indent=2), encoding="utf-8")
    print(f"[+] Wrote {meta_path}")


if __name__ == "__main__":
    main()
