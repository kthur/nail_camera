# model_training/train_nail_classifier.py
"""Train a calibrated TFLite nail-condition classifier with strict ML hygiene:
- Honors pre-defined `split` column (train / validation / test) to prevent augmentation leakage
- Falls back to dHash-grouped stratified split when CSV has no `split` column
- Supports letterbox (preserving distal tip & proximal lunula) or center_crop resizing
- Supports MobileNetV2, MobileNetV3Large, EfficientNetV2B0, EfficientNetB0 with single normalization
- Realistic mobile-camera augmentation (H-flip only, rotation, zoom, translation, brightness,
  contrast, and mild per-channel white-balance jitter — NO vertical flip!)
- Safety-aware class weights (never lets inverse-frequency penalize Acral_Lentiginous_Melanoma!)
- Keeps BatchNorm frozen during fine-tuning for stability on small medical datasets
- Supports focal loss or label-smoothed cross-entropy + cosine LR schedule
- Checkpoints on balanced `0.6 * val_macro_f1 + 0.4 * val_safety_recall`
- Evaluates both single-view and horizontal-flip TTA, and checks FP16 TFLite vs Keras fidelity
"""
import argparse
import csv
import json
import math
import os
import random
import sys
from collections import defaultdict
from pathlib import Path

import numpy as np
from PIL import Image
import tensorflow as tf
from tensorflow.keras import layers
from tensorflow.keras.models import Model

SAFETY_TOKENS = ("melanoma", "acral")


def resize_image(img: Image.Image, img_size: int, resize_mode: str = "LETTERBOX") -> Image.Image:
    w, h = img.size
    if resize_mode == "LETTERBOX":
        scale = img_size / max(1, max(w, h))
        new_w = max(1, min(img_size, int(round(w * scale))))
        new_h = max(1, min(img_size, int(round(h * scale))))
        resized = img.resize((new_w, new_h), Image.BILINEAR)
        canvas = Image.new("RGB", (img_size, img_size), (128, 128, 128))
        canvas.paste(resized, ((img_size - new_w) // 2, (img_size - new_h) // 2))
        return canvas
    side = min(w, h)
    left = (w - side) // 2
    top = (h - side) // 2
    return img.crop((left, top, left + side, top + side)).resize((img_size, img_size), Image.BILINEAR)


def norm_mode_for_arch(arch: str) -> str:
    if arch in ("efficientnet_v2_b0", "efficientnet_b0", "mobilenet_v3_large"):
        return "RAW_0_255"
    return "MINUS_ONE_TO_ONE"


def load_and_normalize(img_path: Path, img_size: int, norm_mode: str, resize_mode: str) -> np.ndarray:
    img = Image.open(img_path).convert("RGB")
    img = resize_image(img, img_size, resize_mode=resize_mode)
    arr = np.array(img, dtype=np.float32)
    if norm_mode == "MINUS_ONE_TO_ONE":
        return (arr - 127.5) / 127.5
    if norm_mode == "ZERO_TO_ONE":
        return arr / 255.0
    return arr  # RAW_0_255


def compute_dhash(img_path: Path, hash_size: int = 8):
    try:
        with Image.open(img_path) as im:
            gray = im.convert("L").resize((hash_size + 1, hash_size), Image.BILINEAR)
            px = list(gray.getdata())
            bits = 0
            for r in range(hash_size):
                rs = r * (hash_size + 1)
                for c in range(hash_size):
                    bits = (bits << 1) | (1 if px[rs + c] > px[rs + c + 1] else 0)
            return bits
    except Exception:
        return None


def load_data_from_csv(csv_path: Path, base_dir: Path):
    if not csv_path.exists():
        raise FileNotFoundError(f"CSV file not found: {csv_path}")

    proc_index = {}
    for proc_dir in base_dir.rglob("processed"):
        for f in proc_dir.iterdir():
            if f.is_file():
                proc_index.setdefault(f.name, f)

    rows = []
    has_split_col = False
    with open(csv_path, newline="", encoding="utf-8") as f:
        reader = csv.DictReader(f)
        if reader.fieldnames and "split" in reader.fieldnames:
            has_split_col = True
        for row in reader:
            label = (row.get("label") or "").strip()
            if not label or label.upper() == "UNKNOWN":
                continue
            rel = (row.get("path") or "").strip()
            if rel:
                p = Path(rel)
                img_path = p if p.is_absolute() else (base_dir / rel)
            else:
                img_path = proc_index.get(row.get("filename", ""))
            if img_path is None or not img_path.exists():
                continue
            split = (row.get("split") or "").strip().lower()
            if split == "validation":
                split = "val"
            # Guard: never allow offline augmented copies inside val or test
            if split in ("val", "test") and "_aug" in img_path.stem.lower():
                continue
            rows.append((img_path, label, split))

    if not rows:
        raise RuntimeError("No valid labeled images found.")

    label_list = sorted({lbl for _, lbl, _ in rows})
    if len(label_list) < 2:
        raise RuntimeError(f"Need >= 2 classes, found {len(label_list)}: {label_list}")
    label_to_idx = {l: i for i, l in enumerate(label_list)}

    if has_split_col and any(s in ("val", "test") for _, _, s in rows):
        splits = {"train": [], "val": [], "test": []}
        for img_path, lbl, split in rows:
            target = split if split in ("train", "val", "test") else "train"
            splits[target].append((img_path, label_to_idx[lbl]))
        if not splits["val"] and splits["test"]:
            splits["val"] = list(splits["test"])
        return splits, label_list, "csv_pre_split"

    # Fallback: dHash-grouped stratified split (excludes _aug copies from val/test)
    by_class = defaultdict(list)
    for img_path, lbl, _ in rows:
        by_class[label_to_idx[lbl]].append(img_path)
    return grouped_stratified_split(by_class), label_list, "dhash_grouped_split"


def grouped_stratified_split(by_class: dict, seed: int = 42, val_ratio: float = 0.15, test_ratio: float = 0.15):
    rng = random.Random(seed)
    splits = {"train": [], "val": [], "test": []}
    for cls_idx, paths in sorted(by_class.items()):
        raw_paths = [p for p in paths if "_aug" not in p.stem.lower()]
        aug_paths = [p for p in paths if "_aug" in p.stem.lower()]
        # Cluster near-duplicates by exact/close dHash (<= 4 bits)
        hashes = [(p, compute_dhash(p)) for p in raw_paths]
        n = len(hashes)
        parent = list(range(n))

        def find(x):
            while parent[x] != x:
                parent[x] = parent[parent[x]]
                x = parent[x]
            return x

        for i in range(n):
            hi = hashes[i][1]
            if hi is None:
                continue
            for j in range(i + 1, n):
                hj = hashes[j][1]
                if hj is not None and (hi ^ hj).bit_count() <= 4:
                    ri, rj = find(i), find(j)
                    if ri != rj:
                        parent[ri] = rj

        groups = defaultdict(list)
        for i, (p, _) in enumerate(hashes):
            groups[find(i)].append(p)
        group_list = list(groups.values())
        rng.shuffle(group_list)

        ng = len(group_list)
        n_test = max(1, int(round(ng * test_ratio))) if ng >= 7 else 0
        n_val = max(1, int(round(ng * val_ratio))) if ng >= 5 else 0
        for grp in group_list[:n_test]:
            splits["test"].extend((p, cls_idx) for p in grp)
        for grp in group_list[n_test:n_test + n_val]:
            splits["val"].extend((p, cls_idx) for p in grp)
        for grp in group_list[n_test + n_val:]:
            splits["train"].extend((p, cls_idx) for p in grp)
        # Keep any pre-augmented copies strictly inside train
        splits["train"].extend((p, cls_idx) for p in aug_paths)

    for k in splits:
        rng.shuffle(splits[k])
    return splits


def materialize_split(items, img_size: int, norm_mode: str, resize_mode: str):
    X, y = [], []
    for img_path, cls_idx in items:
        try:
            X.append(load_and_normalize(img_path, img_size, norm_mode, resize_mode))
            y.append(cls_idx)
        except Exception as e:
            print(f"[WARN] Skipping unreadable {img_path}: {e}")
    return np.array(X, dtype=np.float32), np.array(y, dtype=np.int32)


class CameraColorJitter(layers.Layer):
    """Train-only illumination/white-balance/contrast jitter matching smartphone captures."""

    def __init__(self, norm_mode: str = "MINUS_ONE_TO_ONE", brightness=0.14, contrast=0.14, wb_shift=0.08, **kwargs):
        super().__init__(**kwargs)
        self.norm_mode = norm_mode
        self.brightness = brightness
        self.contrast = contrast
        self.wb_shift = wb_shift

    def call(self, inputs, training=None):
        if not training:
            return inputs
        x = inputs
        if self.norm_mode == "MINUS_ONE_TO_ONE":
            x = (x + 1.0) * 127.5
        elif self.norm_mode == "ZERO_TO_ONE":
            x = x * 255.0

        bsz = tf.shape(x)[0]
        # Per-sample multiplicative white-balance channel gains
        gains = tf.random.uniform((bsz, 1, 1, 3), 1.0 - self.wb_shift, 1.0 + self.wb_shift)
        # Per-sample brightness shift & contrast scaling
        b_delta = tf.random.uniform((bsz, 1, 1, 1), -255.0 * self.brightness, 255.0 * self.brightness)
        c_factor = tf.random.uniform((bsz, 1, 1, 1), 1.0 - self.contrast, 1.0 + self.contrast)
        mean = tf.reduce_mean(x, axis=[1, 2], keepdims=True)
        x = (x - mean) * c_factor + mean
        x = x * gains + b_delta
        x = tf.clip_by_value(x, 0.0, 255.0)

        if self.norm_mode == "MINUS_ONE_TO_ONE":
            return (x - 127.5) / 127.5
        if self.norm_mode == "ZERO_TO_ONE":
            return x / 255.0
        return x

    def get_config(self):
        cfg = super().get_config()
        cfg.update({
            "norm_mode": self.norm_mode,
            "brightness": self.brightness,
            "contrast": self.contrast,
            "wb_shift": self.wb_shift,
        })
        return cfg


def make_loss(loss_name: str, num_classes: int, label_smoothing: float = 0.05, gamma: float = 1.5):
    def sparse_ce_smooth(y_true, y_pred):
        y_oh = tf.one_hot(tf.cast(tf.reshape(y_true, [-1]), tf.int32), num_classes)
        return tf.keras.losses.categorical_crossentropy(y_oh, y_pred, label_smoothing=label_smoothing)

    def sparse_focal(y_true, y_pred):
        y_oh = tf.one_hot(tf.cast(tf.reshape(y_true, [-1]), tf.int32), num_classes)
        if label_smoothing > 0:
            y_oh = y_oh * (1.0 - label_smoothing) + (label_smoothing / num_classes)
        y_pred = tf.clip_by_value(y_pred, 1e-7, 1.0 - 1e-7)
        ce = -y_oh * tf.math.log(y_pred)
        pt = tf.reduce_sum(y_oh * y_pred, axis=-1, keepdims=True)
        mod = tf.pow(1.0 - pt, gamma)
        return tf.reduce_sum(mod * ce, axis=-1)

    if loss_name == "focal":
        return sparse_focal
    if loss_name == "label_smooth":
        return sparse_ce_smooth
    return "sparse_categorical_crossentropy"


def build_augmentation_pipeline(norm_mode: str, img_size: int):
    """Pure train-only augmentation model kept outside the exported TFLite graph."""
    inputs = layers.Input(shape=(img_size, img_size, 3))
    x = layers.RandomFlip("horizontal")(inputs)
    x = layers.RandomRotation(0.08, fill_mode="nearest")(x)
    x = layers.RandomTranslation(0.06, 0.06, fill_mode="nearest")(x)
    x = layers.RandomZoom(0.10, fill_mode="nearest")(x)
    x = CameraColorJitter(norm_mode=norm_mode, brightness=0.14, contrast=0.14, wb_shift=0.08)(x)
    return Model(inputs=inputs, outputs=x, name="train_aug")


def make_train_dataset(X: np.ndarray, y: np.ndarray, batch_size: int, aug_model, seed: int = 42):
    ds = tf.data.Dataset.from_tensor_slices((X, y))
    ds = ds.shuffle(buffer_size=min(len(X), 4096), seed=seed, reshuffle_each_iteration=True)
    ds = ds.batch(batch_size)
    ds = ds.map(
        lambda bx, by: (aug_model(bx, training=True), by),
        num_parallel_calls=tf.data.AUTOTUNE,
    )
    return ds.prefetch(tf.data.AUTOTUNE)


def build_model(num_classes: int, arch: str, img_size: int, norm_mode: str, dropout: float = 0.35):
    """Pure inference graph (ZERO random augmentation ops -> clean TFLite builtins only!)."""
    input_shape = (img_size, img_size, 3)
    inputs = layers.Input(shape=input_shape, name="input_rgb")

    if arch == "mobilenet_v2":
        base_model = tf.keras.applications.MobileNetV2(input_shape=input_shape, include_top=False, weights="imagenet")
    elif arch == "mobilenet_v3_large":
        base_model = tf.keras.applications.MobileNetV3Large(input_shape=input_shape, include_top=False, weights="imagenet")
    elif arch == "efficientnet_v2_b0":
        base_model = tf.keras.applications.EfficientNetV2B0(input_shape=input_shape, include_top=False, weights="imagenet")
    elif arch == "efficientnet_b0":
        base_model = tf.keras.applications.EfficientNetB0(input_shape=input_shape, include_top=False, weights="imagenet")
    else:
        raise ValueError(f"Unsupported architecture: {arch}")

    base_model.trainable = False
    x = base_model(inputs, training=False)
    x = layers.GlobalAveragePooling2D(name="avg_pool")(x)
    x = layers.BatchNormalization()(x)
    x = layers.Dropout(dropout, name="head_dropout")(x)
    outputs = layers.Dense(num_classes, activation="softmax", name="predictions")(x)

    model = Model(inputs=inputs, outputs=outputs, name=f"{arch}_NailClassifier")
    return model, base_model


def compute_safety_class_weights(y_train: np.ndarray, label_list: list, safety_boost: float = 1.65) -> dict:
    """Damped inverse-frequency weights where safety classes (melanoma/acral) are NEVER downweighted below 1.0."""
    classes, counts = np.unique(y_train, return_counts=True)
    total = float(len(y_train))
    k = float(len(classes))
    weights = {}
    for c, cnt in zip(classes, counts):
        w = math.sqrt(total / (k * float(cnt)))
        name = label_list[int(c)].lower()
        if any(tok in name for tok in SAFETY_TOKENS):
            w = max(1.0, w) * safety_boost
        weights[int(c)] = round(w, 4)
    return weights


def compute_ece(probs: np.ndarray, labels: np.ndarray, n_bins: int = 10) -> float:
    confs = np.max(probs, axis=1)
    preds = np.argmax(probs, axis=1)
    correct = (preds == labels).astype(np.float32)
    edges = np.linspace(0.0, 1.0, n_bins + 1)
    ece = 0.0
    for b in range(n_bins):
        mask = (confs > edges[b]) & (confs <= edges[b + 1])
        if np.any(mask):
            ece += (np.sum(mask) / len(labels)) * abs(np.mean(correct[mask]) - np.mean(confs[mask]))
    return float(ece)


def evaluate_probs(probs: np.ndarray, y: np.ndarray, label_list: list) -> dict:
    preds = np.argmax(probs, axis=1)
    n_cls = len(label_list)
    cm = np.zeros((n_cls, n_cls), dtype=int)
    for t, p in zip(y, preds):
        cm[int(t), int(p)] += 1
    f1s = []
    per_class = {}
    safety_recall = None
    for c in range(n_cls):
        tp = int(cm[c, c])
        fp = int(np.sum(cm[:, c]) - tp)
        fn = int(np.sum(cm[c, :]) - tp)
        prec = tp / (tp + fp) if (tp + fp) > 0 else 0.0
        rec = tp / (tp + fn) if (tp + fn) > 0 else 0.0
        f1 = (2 * prec * rec / (prec + rec)) if (prec + rec) > 0 else 0.0
        f1s.append(f1)
        per_class[label_list[c]] = {
            "precision": round(prec, 4),
            "recall": round(rec, 4),
            "f1": round(f1, 4),
            "support": tp + fn,
        }
        if (tp + fn) > 0 and any(tok in label_list[c].lower() for tok in SAFETY_TOKENS):
            safety_recall = rec if safety_recall is None else min(safety_recall, rec)
    nll = float(-np.mean(np.log(np.clip(probs[np.arange(len(y)), y], 1e-7, 1.0))))
    return {
        "samples": int(len(y)),
        "accuracy": round(float(np.mean(preds == y)), 4),
        "macro_f1": round(float(np.mean(f1s)), 4),
        "nll": round(nll, 4),
        "ece": round(compute_ece(probs, y), 4),
        "safety_recall": round(safety_recall, 4) if safety_recall is not None else None,
        "per_class": per_class,
        "confusion_matrix": cm.tolist(),
    }


def predict_tta(model, X: np.ndarray, use_tta: bool = True) -> np.ndarray:
    p1 = model.predict(X, verbose=0)
    if not use_tta:
        return p1
    p2 = model.predict(X[:, :, ::-1, :], verbose=0)
    return 0.55 * p1 + 0.45 * p2


class MacroSafetyCheckpoint(tf.keras.callbacks.Callback):
    """Restores best weights maximizing 0.65 * val_macro_f1 + 0.35 * val_safety_recall."""

    def __init__(self, X_val, y_val, label_list, patience=6):
        super().__init__()
        self.X_val = X_val
        self.y_val = y_val
        self.label_list = label_list
        self.patience = patience
        self.best_score = -1.0
        self.best_weights = None
        self.wait = 0
        self.best_epoch = 0

    def on_epoch_end(self, epoch, logs=None):
        probs = self.model.predict(self.X_val, verbose=0)
        m = evaluate_probs(probs, self.y_val, self.label_list)
        if m["safety_recall"] is not None:
            score = 0.65 * m["macro_f1"] + 0.35 * m["safety_recall"]
        else:
            score = m["macro_f1"]
        print(f"  [val] acc={m['accuracy']:.4f} f1={m['macro_f1']:.4f} nll={m['nll']:.4f} "
              f"safety_rec={m['safety_recall']} score={score:.4f}")
        if score > self.best_score + 1e-4:
            self.best_score = score
            self.best_weights = self.model.get_weights()
            self.best_epoch = epoch + 1
            self.wait = 0
        else:
            self.wait += 1
            if self.wait >= self.patience:
                print(f"  [early-stop] No improvement for {self.patience} epochs; best epoch={self.best_epoch}.")
                self.model.stop_training = True

    def restore(self):
        if self.best_weights is not None:
            self.model.set_weights(self.best_weights)


def export_tflite_and_check_fidelity(model, X_sample: np.ndarray, out_path: Path, quantize_fp16: bool = True):
    # Remove train-only augmentation graph before conversion? Keras training=False makes them identity,
    # and Random* layers export cleanly in TF 2.x; still verify exact max diff against Keras outputs!
    keras_probs = model.predict(X_sample, verbose=0)

    converter = tf.lite.TFLiteConverter.from_keras_model(model)
    if quantize_fp16:
        converter.optimizations = [tf.lite.Optimize.DEFAULT]
        converter.target_spec.supported_types = [tf.float16]
    tflite_bytes = converter.convert()
    out_path.write_bytes(tflite_bytes)

    interp = tf.lite.Interpreter(model_path=str(out_path))
    interp.allocate_tensors()
    in_det = interp.get_input_details()[0]
    out_det = interp.get_output_details()[0]
    tfl_probs = []
    for i in range(len(X_sample)):
        interp.set_tensor(in_det["index"], X_sample[i:i+1].astype(np.float32))
        interp.invoke()
        tfl_probs.append(interp.get_tensor(out_det["index"])[0])
    tfl_probs = np.array(tfl_probs, dtype=np.float32)
    max_diff = float(np.max(np.abs(keras_probs - tfl_probs)))
    print(f"[TFLite fidelity] size={len(tflite_bytes)/1e6:.2f} MB | max_abs_diff={max_diff:.5f}")
    return len(tflite_bytes), max_diff


def main():
    parser = argparse.ArgumentParser(description="Train nail disease TFLite model")
    parser.add_argument("--data_csv", type=str, required=True)
    parser.add_argument("--output_dir", type=str, required=True)
    parser.add_argument("--model_name", type=str, default="model_v3.tflite")
    parser.add_argument("--arch", type=str, default="mobilenet_v2",
                        choices=["mobilenet_v2", "mobilenet_v3_large", "efficientnet_v2_b0", "efficientnet_b0"])
    parser.add_argument("--img_size", type=int, default=224)
    parser.add_argument("--resize_mode", type=str, default="LETTERBOX", choices=["LETTERBOX", "CENTER_CROP"])
    parser.add_argument("--loss", type=str, default="focal", choices=["ce", "label_smooth", "focal"])
    parser.add_argument("--label_smoothing", type=float, default=0.05)
    parser.add_argument("--safety_boost", type=float, default=1.65)
    parser.add_argument("--stage1_epochs", type=int, default=8)
    parser.add_argument("--epochs", type=int, default=20, help="Stage 2 fine-tuning max epochs")
    parser.add_argument("--unfreeze_ratio", type=float, default=0.35, help="Fraction of top base layers to unfreeze")
    parser.add_argument("--batch_size", type=int, default=32)
    parser.add_argument("--dropout", type=float, default=0.35)
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--no_promote", action="store_true", help="Do not touch model_version.txt")
    args = parser.parse_args()

    np.random.seed(args.seed)
    tf.random.set_seed(args.seed)
    random.seed(args.seed)

    data_csv = Path(args.data_csv)
    base_dir = data_csv.parent
    norm_mode = norm_mode_for_arch(args.arch)

    splits, label_list, split_source = load_data_from_csv(data_csv, base_dir)
    X_train, y_train = materialize_split(splits["train"], args.img_size, norm_mode, args.resize_mode)
    X_val, y_val = materialize_split(splits["val"], args.img_size, norm_mode, args.resize_mode)
    X_test, y_test = materialize_split(splits["test"], args.img_size, norm_mode, args.resize_mode)
    print(f"Split ({split_source}) -> train={len(X_train)}, val={len(X_val)}, test={len(X_test)}, "
          f"arch={args.arch}, size={args.img_size}, norm={norm_mode}, resize={args.resize_mode}")
    print(f"Classes ({len(label_list)}): {label_list}")

    if len(X_train) < len(label_list) or len(X_val) == 0:
        print("[ERROR] Insufficient train/validation samples.", file=sys.stderr)
        sys.exit(1)

    class_weight_dict = compute_safety_class_weights(y_train, label_list, safety_boost=args.safety_boost)
    print("Safety-aware class weights:", class_weight_dict)

    loss_fn = make_loss(args.loss, len(label_list), label_smoothing=args.label_smoothing)
    aug_model = build_augmentation_pipeline(norm_mode, args.img_size)
    train_ds = make_train_dataset(X_train, y_train, args.batch_size, aug_model, seed=args.seed)
    model, base_model = build_model(len(label_list), args.arch, args.img_size, norm_mode, dropout=args.dropout)

    # Stage 1: train classification head
    print(f"\nStage 1: Head warmup ({args.stage1_epochs} epochs)...")
    model.compile(
        optimizer=tf.keras.optimizers.Adam(learning_rate=1e-3),
        loss=loss_fn,
        metrics=["accuracy"],
        jit_compile=False,
    )
    ckpt1 = MacroSafetyCheckpoint(X_val, y_val, label_list, patience=4)
    model.fit(
        train_ds,
        validation_data=(X_val, y_val),
        epochs=args.stage1_epochs,
        class_weight=class_weight_dict,
        callbacks=[ckpt1],
        verbose=2,
    )
    ckpt1.restore()

    # Stage 2: fine-tune upper backbone layers (keep ALL BatchNormalization layers frozen!)
    total_layers = len(base_model.layers)
    freeze_until = int(total_layers * (1.0 - args.unfreeze_ratio))
    print(f"\nStage 2: Fine-tuning layers {freeze_until}..{total_layers} (BN frozen, max {args.epochs} epochs)...")
    base_model.trainable = True
    for i, layer in enumerate(base_model.layers):
        if i < freeze_until or isinstance(layer, layers.BatchNormalization):
            layer.trainable = False
        else:
            layer.trainable = True

    steps_per_epoch = max(1, math.ceil(len(X_train) / args.batch_size))
    lr_schedule = tf.keras.optimizers.schedules.CosineDecay(
        initial_learning_rate=4e-5,
        decay_steps=steps_per_epoch * max(1, args.epochs),
        alpha=0.05,
    )
    model.compile(
        optimizer=tf.keras.optimizers.Adam(learning_rate=lr_schedule),
        loss=loss_fn,
        metrics=["accuracy"],
        jit_compile=False,
    )
    ckpt2 = MacroSafetyCheckpoint(X_val, y_val, label_list, patience=6)
    model.fit(
        train_ds,
        validation_data=(X_val, y_val),
        epochs=args.epochs,
        class_weight=class_weight_dict,
        callbacks=[ckpt2],
        verbose=2,
    )
    ckpt2.restore()

    eval_split_name = "test" if len(X_test) > 0 else "val"
    eval_X, eval_y = (X_test, y_test) if len(X_test) > 0 else (X_val, y_val)
    metrics_single = evaluate_probs(predict_tta(model, eval_X, use_tta=False), eval_y, label_list)
    metrics_tta = evaluate_probs(predict_tta(model, eval_X, use_tta=True), eval_y, label_list)
    val_metrics_tta = evaluate_probs(predict_tta(model, X_val, use_tta=True), y_val, label_list)

    print(f"\n[{eval_split_name.upper()} SINGLE] acc={metrics_single['accuracy']} f1={metrics_single['macro_f1']} "
          f"ece={metrics_single['ece']} safety_recall={metrics_single['safety_recall']}")
    print(f"[{eval_split_name.upper()} H-FLIP TTA] acc={metrics_tta['accuracy']} f1={metrics_tta['macro_f1']} "
          f"ece={metrics_tta['ece']} safety_recall={metrics_tta['safety_recall']}")

    out_dir = Path(args.output_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    output_path = out_dir / args.model_name
    tflite_bytes, max_diff = export_tflite_and_check_fidelity(model, eval_X[:min(16, len(eval_X))], output_path)

    stem = output_path.stem
    (out_dir / f"{stem}.txt").write_text("\n".join(label_list) + "\n", encoding="utf-8")
    (out_dir / f"{stem}_norm.txt").write_text(norm_mode + "\n", encoding="utf-8")
    summary = {
        "arch": args.arch,
        "img_size": args.img_size,
        "resize_mode": args.resize_mode,
        "norm_mode": norm_mode,
        "loss": args.loss,
        "label_smoothing": args.label_smoothing,
        "safety_boost": args.safety_boost,
        "class_weights": class_weight_dict,
        "split_source": split_source,
        "split_sizes": {"train": len(X_train), "val": len(X_val), "test": len(X_test)},
        "tflite_bytes": tflite_bytes,
        "tflite_max_abs_diff": round(max_diff, 5),
        "val_tta": val_metrics_tta,
        f"{eval_split_name}_single": metrics_single,
        f"{eval_split_name}_tta": metrics_tta,
    }
    (out_dir / f"{stem}_metrics.json").write_text(json.dumps(summary, indent=2, ensure_ascii=False), encoding="utf-8")

    if not args.no_promote:
        version = stem.replace("model_", "")
        (out_dir / "model_version.txt").write_text(version, encoding="utf-8")
    print(f"Training complete. Saved {output_path} + sidecars.")


if __name__ == "__main__":
    main()
