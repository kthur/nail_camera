# scripts/evaluate_roi_pipeline.py
"""Evaluate the Phase B 2-stage pipeline (nail_roi_v1.tflite -> model_v3.tflite)
on uncropped full photos aligned to a strict zero-overlap split CSV.

Compares:
1. Full uncropped photo -> classifier directly (baseline worst-case framing)
2. Full uncropped photo -> ROI mask crop (with fallback) -> classifier (2-stage pipeline)
"""
import argparse
import csv
import hashlib
import json
import os
import sys
import time
from pathlib import Path

import numpy as np
from PIL import Image
from scipy import ndimage

os.environ.setdefault("TF_CPP_MIN_LOG_LEVEL", "2")
import tensorflow as tf

IMAGE_EXTS = {".jpg", ".jpeg", ".png", ".bmp", ".webp"}


def unique_filename(source_name: str, img_file: Path) -> str:
    digest = hashlib.sha1(str(img_file).encode("utf-8")).hexdigest()[:8]
    return f"{source_name}_{digest}_{img_file.stem}.jpg"


def letterbox_rgb(img: Image.Image, size: int):
    w, h = img.size
    scale = size / max(1, max(w, h))
    nw = max(1, min(size, int(round(w * scale))))
    nh = max(1, min(size, int(round(h * scale))))
    resized = img.resize((nw, nh), Image.BILINEAR)
    canvas = Image.new("RGB", (size, size), (128, 128, 128))
    ox = (size - nw) // 2
    oy = (size - nh) // 2
    canvas.paste(resized, (ox, oy))
    return canvas, (w, h, nw, nh, ox, oy, scale)


def crop_with_roi(img: Image.Image, roi_interp, roi_in, roi_out, margin: float = 0.12,
                  min_area: float = 0.03, max_area: float = 0.95, thresh: float = 0.5):
    roi_size = int(roi_in["shape"][1])
    lb, (w, h, nw, nh, ox, oy, scale) = letterbox_rgb(img, roi_size)
    arr = (np.asarray(lb, dtype=np.float32) / 127.5 - 1.0)[None, ...]
    roi_interp.set_tensor(roi_in["index"], arr)
    roi_interp.invoke()
    prob = roi_interp.get_tensor(roi_out["index"])[0, ..., 0]
    binary = prob >= thresh
    if binary.sum() == 0:
        return central_fallback(img), True

    labeled, n = ndimage.label(binary)
    if n == 0:
        return central_fallback(img), True
    sizes = ndimage.sum(binary, labeled, range(1, n + 1))
    comp = labeled == (int(np.argmax(sizes)) + 1)
    # Compute area ratio relative to non-padded image content
    valid = prob[oy:oy + nh, ox:ox + nw]
    area_ratio = float(comp[oy:oy + nh, ox:ox + nw].sum() / max(1, valid.size))
    if area_ratio < min_area or area_ratio > max_area:
        return central_fallback(img), True

    ys, xs = np.where(comp)
    x0 = (int(xs.min()) - ox) / scale
    y0 = (int(ys.min()) - oy) / scale
    x1 = (int(xs.max()) + 1 - ox) / scale
    y1 = (int(ys.max()) + 1 - oy) / scale
    x0, y0 = max(0.0, x0), max(0.0, y0)
    x1, y1 = min(float(w), x1), min(float(h), y1)
    bw, bh = x1 - x0, y1 - y0
    if bw < 8 or bh < 8:
        return central_fallback(img), True
    px, py = bw * margin, bh * margin
    box = (int(max(0, x0 - px)), int(max(0, y0 - py)), int(min(w, x1 + px)), int(min(h, y1 + py)))
    return img.crop(box), False


def central_fallback(img: Image.Image) -> Image.Image:
    w, h = img.size
    cx, cy = int(w * 0.08), int(h * 0.08)
    cw, ch = max(1, int(w * 0.84)), max(1, int(h * 0.84))
    return img.crop((cx, cy, min(w, cx + cw), min(h, cy + ch)))


def apply_cal(probs: np.ndarray, temp: float, biases: np.ndarray) -> np.ndarray:
    eps = 1e-7
    logits = np.log(np.clip(probs, eps, 1.0)) / max(temp, 1e-4)
    if biases.size == probs.shape[-1]:
        logits = logits + biases
    logits = logits - logits.max(axis=-1, keepdims=True)
    e = np.exp(logits)
    return e / e.sum(axis=-1, keepdims=True)


def run_classifier(img: Image.Image, cls_interp, cls_in, cls_out, temp: float, biases: np.ndarray, tta: bool = True):
    size = int(cls_in["shape"][1])
    lb, _ = letterbox_rgb(img, size)
    arr = np.asarray(lb, dtype=np.float32) / 127.5 - 1.0
    if tta:
        views = [arr, np.fliplr(arr)]
        weights = [2.0, 1.5]
        # Inner 84% inset mirrors NailClassifier.getMultiCrops
        lw, lh = lb.size
        ix, iy = int(lw * 0.08), int(lh * 0.08)
        inner = lb.crop((ix, iy, lw - ix, lh - iy)).resize((size, size), Image.BILINEAR)
        views.append(np.asarray(inner, dtype=np.float32) / 127.5 - 1.0)
        weights.append(1.0)
    else:
        views = [arr]
        weights = [1.0]

    acc = None
    wsum = 0.0
    for v, wt in zip(views, weights):
        cls_interp.set_tensor(cls_in["index"], v[None, ...])
        cls_interp.invoke()
        raw = cls_interp.get_tensor(cls_out["index"])[0]
        cal = apply_cal(raw, temp, biases)
        acc = cal * wt if acc is None else (acc + cal * wt)
        wsum += wt
    return acc / wsum


def compute_metrics(y_true: np.ndarray, probs: np.ndarray, labels: list[str], safety_idx: int):
    preds = probs.argmax(axis=1)
    n = len(y_true)
    acc = float((preds == y_true).mean())
    nll = float(-np.log(np.clip(probs[np.arange(n), y_true], 1e-7, 1.0)).mean())
    confs = probs.max(axis=1)
    hits = (preds == y_true).astype(np.float32)
    ece = 0.0
    for b in range(10):
        lo, hi = b / 10.0, (b + 1) / 10.0
        m = (confs >= lo) & (confs < hi if b < 9 else confs <= hi)
        if m.any():
            ece += m.mean() * abs(hits[m].mean() - confs[m].mean())
    f1s = []
    for c in range(len(labels)):
        tp = int(((preds == c) & (y_true == c)).sum())
        fp = int(((preds == c) & (y_true != c)).sum())
        fn = int(((preds != c) & (y_true == c)).sum())
        p = tp / (tp + fp) if (tp + fp) else 0.0
        r = tp / (tp + fn) if (tp + fn) else 0.0
        f1s.append(2 * p * r / (p + r) if (p + r) else 0.0)
    s_mask = y_true == safety_idx
    s_rec = float((preds[s_mask] == safety_idx).mean()) if s_mask.any() else 0.0
    return {
        "samples": int(n),
        "accuracy": round(acc, 4),
        "macro_f1": round(float(np.mean(f1s)), 4),
        "nll": round(nll, 4),
        "ece": round(float(ece), 4),
        "safety_recall": round(s_rec, 4),
        "per_class_f1": {labels[c]: round(f1s[c], 4) for c in range(len(labels))},
    }


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--roi-model", type=str, default="datasets/candidates/nail_roi_v1.tflite")
    parser.add_argument("--cls-model", type=str, default="app/src/main/assets/model_v3.tflite")
    parser.add_argument("--labels", type=str, default="app/src/main/assets/model_v3.txt")
    parser.add_argument("--calibration", type=str, default="app/src/main/assets/model_v3_calibration.json")
    parser.add_argument("--split-csv", type=str, default="datasets/all_nail_data_v2.csv")
    parser.add_argument("--raw-images-dir", type=str, default="datasets/kattab_segmented/images")
    parser.add_argument("--source-name", type=str, default="kattab_segmented")
    parser.add_argument("--out-json", type=str, default="datasets/candidates/phase_b_roi_gate.json")
    args = parser.parse_args()

    root = Path(__file__).resolve().parent.parent
    labels = [l.strip() for l in (root / args.labels).read_text(encoding="utf-8").splitlines() if l.strip()]
    lbl_to_idx = {l: i for i, l in enumerate(labels)}
    safety_idx = next((i for i, l in enumerate(labels) if "melanoma" in l.lower()), 0)

    cal = json.loads((root / args.calibration).read_text(encoding="utf-8"))
    temp = float(cal.get("temperature", 1.0))
    biases = np.asarray(cal.get("class_biases", []), dtype=np.float32)

    test_by_name = {}
    with open(root / args.split_csv, newline="", encoding="utf-8") as f:
        for row in csv.DictReader(f):
            if row["split"] == "test" and row["label"] in lbl_to_idx:
                test_by_name[row["filename"]] = lbl_to_idx[row["label"]]

    raw_items = []
    for img_file in sorted((root / args.raw_images_dir).rglob("*")):
        if not img_file.is_file() or img_file.suffix.lower() not in IMAGE_EXTS:
            continue
        k = unique_filename(args.source_name, img_file)
        if k in test_by_name:
            raw_items.append((img_file, test_by_name[k]))
    print(f"[DATA] Evaluating {len(raw_items)} uncropped test photos from {args.split_csv}")

    roi_interp = tf.lite.Interpreter(model_path=str(root / args.roi_model))
    roi_interp.allocate_tensors()
    roi_in, roi_out = roi_interp.get_input_details()[0], roi_interp.get_output_details()[0]

    cls_interp = tf.lite.Interpreter(model_path=str(root / args.cls_model))
    cls_interp.allocate_tensors()
    cls_in, cls_out = cls_interp.get_input_details()[0], cls_interp.get_output_details()[0]

    y_true = []
    probs_uncropped, probs_roi = [], []
    fallbacks = 0
    roi_times_ms = []

    for img_file, idx in raw_items:
        with Image.open(img_file) as im:
            rgb = im.convert("RGB")
            probs_uncropped.append(run_classifier(rgb, cls_interp, cls_in, cls_out, temp, biases, tta=True))
            t0 = time.perf_counter()
            cropped, used_fb = crop_with_roi(rgb, roi_interp, roi_in, roi_out)
            roi_times_ms.append((time.perf_counter() - t0) * 1000.0)
            if used_fb:
                fallbacks += 1
            probs_roi.append(run_classifier(cropped, cls_interp, cls_in, cls_out, temp, biases, tta=True))
            y_true.append(idx)

    y_true = np.asarray(y_true, dtype=np.int64)
    m_unc = compute_metrics(y_true, np.asarray(probs_uncropped), labels, safety_idx)
    m_roi = compute_metrics(y_true, np.asarray(probs_roi), labels, safety_idx)
    gate = {
        "uncropped_direct": m_unc,
        "two_stage_roi_plus_cls": m_roi,
        "roi_fallback_count": int(fallbacks),
        "roi_fallback_rate": round(fallbacks / max(1, len(raw_items)), 4),
        "avg_roi_crop_ms_cpu": round(float(np.mean(roi_times_ms)), 2),
        "gate_targets": {
            "accuracy_ge_0_85": m_roi["accuracy"] >= 0.85,
            "nll_le_0_50": m_roi["nll"] <= 0.50,
            "safety_recall_ge_0_96": m_roi["safety_recall"] >= 0.96,
        },
    }
    print(json.dumps(gate, indent=2))
    out_p = root / args.out_json
    out_p.parent.mkdir(parents=True, exist_ok=True)
    out_p.write_text(json.dumps(gate, indent=2), encoding="utf-8")


if __name__ == "__main__":
    main()
