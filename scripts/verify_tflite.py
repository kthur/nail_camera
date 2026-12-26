import argparse
import json
import math
import os
import sys
from pathlib import Path
import numpy as np
from PIL import Image

os.environ["CUDA_VISIBLE_DEVICES"] = "-1"

PROJECT_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_MODEL_PATH = PROJECT_ROOT / "app" / "src" / "main" / "assets" / "nail_classifier.tflite"
DEFAULT_LABELS_PATH = PROJECT_ROOT / "app" / "src" / "main" / "assets" / "nail_classifier.txt"
DEFAULT_VAL_DIR = Path(
    os.getenv("NAIL_VAL_DIR", os.path.join(os.path.expanduser("~"), ".cache", "kagglehub",
                                           "datasets", "nikhilgurav21", "nail-disease-detection-dataset",
                                           "versions", "1", "data", "validation"))
)
SAFETY_TOKENS = ("melanoma", "acral")


def load_labels(path: Path):
    with open(path, "r", encoding="utf-8") as f:
        return [line.strip() for line in f if line.strip()]


def load_norm_mode(model_path: Path, explicit: str = None) -> str:
    if explicit:
        return explicit.strip().upper()
    norm_file = model_path.with_name(f"{model_path.stem}_norm.txt")
    if norm_file.exists():
        val = norm_file.read_text(encoding="utf-8").strip().upper()
        if val:
            return val
    return "MINUS_ONE_TO_ONE"


def load_calibration_meta(model_path: Path) -> dict:
    cal_file = model_path.with_name(f"{model_path.stem}_calibration.json")
    if cal_file.exists():
        try:
            return json.loads(cal_file.read_text(encoding="utf-8"))
        except Exception:
            pass
    return {}


def resize_with_mode(img: Image.Image, target_w: int, target_h: int, resize_mode: str = "CENTER_CROP") -> Image.Image:
    w, h = img.size
    if resize_mode == "LETTERBOX":
        scale = min(target_w / max(1, w), target_h / max(1, h))
        new_w = max(1, min(target_w, int(round(w * scale))))
        new_h = max(1, min(target_h, int(round(h * scale))))
        resized = img.resize((new_w, new_h), Image.BILINEAR)
        canvas = Image.new("RGB", (target_w, target_h), (128, 128, 128))
        canvas.paste(resized, ((target_w - new_w) // 2, (target_h - new_h) // 2))
        return canvas

    dst_aspect = target_w / target_h
    src_aspect = w / h if h > 0 else dst_aspect
    if abs(src_aspect - dst_aspect) > 0.05:
        if src_aspect > dst_aspect:
            crop_w = int(h * dst_aspect)
            cx = (w - crop_w) // 2
            img = img.crop((cx, 0, cx + crop_w, h))
        else:
            crop_h = int(w / dst_aspect)
            cy = (h - crop_h) // 2
            img = img.crop((0, cy, w, cy + crop_h))
    return img.resize((target_w, target_h), Image.BILINEAR)


def preprocess_image(img_path: Path, target_w: int, target_h: int, norm_mode: str = "MINUS_ONE_TO_ONE",
                     resize_mode: str = "CENTER_CROP", dtype=np.float32):
    img = Image.open(img_path).convert("RGB")
    img = resize_with_mode(img, target_w, target_h, resize_mode=resize_mode)
    if dtype == np.uint8:
        return np.expand_dims(np.array(img, dtype=np.uint8), axis=0)
    arr = np.array(img, dtype=np.float32)
    if norm_mode in ("ZERO_TO_ONE", "0_1"):
        arr = arr / 255.0
    elif norm_mode in ("RAW_0_255", "0_255"):
        pass
    else:
        arr = (arr - 127.5) / 127.5
    return np.expand_dims(arr, axis=0)


def apply_cal(probs: np.ndarray, temperature: float = 1.0, class_biases=None) -> np.ndarray:
    t = float(temperature) if (temperature and math.isfinite(temperature) and temperature > 0) else 1.0
    use_bias = class_biases is not None and len(class_biases) == len(probs)
    if not use_bias and abs(t - 1.0) < 1e-4:
        return probs
    logits = np.log(np.clip(probs.astype(np.float64), 1e-7, 1.0)) / t
    if use_bias:
        logits = logits + np.array(class_biases, dtype=np.float64)
    logits = np.clip(logits - np.max(logits), -60.0, 60.0)
    exps = np.exp(logits)
    return (exps / np.sum(exps)).astype(np.float32)


def compute_ece(probs: np.ndarray, labels: np.ndarray, n_bins: int = 10) -> float:
    confs = np.max(probs, axis=1)
    preds = np.argmax(probs, axis=1)
    correct = (preds == labels).astype(np.float32)
    edges = np.linspace(0.0, 1.0, n_bins + 1)
    ece = 0.0
    for i in range(n_bins):
        mask = (confs > edges[i]) & (confs <= edges[i + 1])
        if np.any(mask):
            ece += (np.sum(mask) / len(labels)) * abs(np.mean(correct[mask]) - np.mean(confs[mask]))
    return float(ece)


def compute_nll(probs: np.ndarray, labels: np.ndarray) -> float:
    p = np.clip(probs[np.arange(len(labels)), labels], 1e-7, 1.0)
    return float(-np.mean(np.log(p)))


def verify_tflite(model_path: Path, labels_path: Path, val_dir: Path, norm_mode: str = None,
                  resize_mode: str = None, use_tta: bool = False):
    try:
        import tensorflow as tf
    except ImportError:
        print("TensorFlow not installed. Please install it to verify TFLite model.")
        return 1

    if not model_path.exists() or not labels_path.exists():
        print(f"Missing model ({model_path}) or labels ({labels_path}).")
        return 1

    labels = load_labels(labels_path)
    meta = load_calibration_meta(model_path)
    resolved_norm = load_norm_mode(model_path, norm_mode)
    resolved_resize = (resize_mode or meta.get("resize_mode") or "CENTER_CROP").upper()
    temp = float(meta.get("temperature", 1.0) or 1.0)
    temp_file = model_path.with_name(f"{model_path.stem}_temp.txt")
    if temp_file.exists() and "temperature" not in meta:
        try:
            temp = float(temp_file.read_text(encoding="utf-8").strip())
        except Exception:
            pass
    biases = meta.get("class_biases")

    interpreter = tf.lite.Interpreter(model_path=str(model_path))
    interpreter.allocate_tensors()

    input_details = interpreter.get_input_details()[0]
    output_details = interpreter.get_output_details()[0]
    in_shape = input_details["shape"]
    out_shape = output_details["shape"]
    target_h, target_w = int(in_shape[1]), int(in_shape[2])
    num_classes = int(out_shape[1])

    print(
        f"Model: {model_path.name} | Input: {in_shape.tolist()} | Output: {out_shape.tolist()} "
        f"| Labels: {len(labels)} | Norm: {resolved_norm} | Resize: {resolved_resize} | T: {temp:.4f}"
    )
    if num_classes < 2 or num_classes != len(labels):
        print(f"[FAIL] Model contract mismatch: output classes={num_classes}, labels={len(labels)}")
        return 2

    if not val_dir.exists():
        print(f"[WARN] Validation directory not found at {val_dir}. Contract check passed; skipping accuracy eval.")
        return 0

    categories = sorted([d.name for d in val_dir.iterdir() if d.is_dir()])
    class_to_idx = {label.lower(): idx for idx, label in enumerate(labels)}
    cm = np.zeros((num_classes, num_classes), dtype=int)
    all_raw, all_cal, all_true = [], [], []

    for cat in categories:
        actual_idx = class_to_idx.get(cat.lower())
        if actual_idx is None:
            print(f"[WARN] Skipping unknown category: {cat}")
            continue
        cat_dir = val_dir / cat
        images = sorted(p for p in cat_dir.iterdir() if p.suffix.lower() in {".jpg", ".jpeg", ".png", ".webp", ".bmp"})
        for img_path in images:
            x = preprocess_image(img_path, target_w, target_h, norm_mode=resolved_norm,
                                 resize_mode=resolved_resize, dtype=input_details["dtype"])
            interpreter.set_tensor(input_details["index"], x)
            interpreter.invoke()
            probs = interpreter.get_tensor(output_details["index"])[0].copy()
            if use_tta:
                x_flip = x[:, :, ::-1, :].copy()
                interpreter.set_tensor(input_details["index"], x_flip)
                interpreter.invoke()
                probs_flip = interpreter.get_tensor(output_details["index"])[0]
                probs = 0.55 * probs + 0.45 * probs_flip

            if not np.all(np.isfinite(probs)):
                print(f"[FAIL] Non-finite output for {img_path}")
                return 3
            cal_probs = apply_cal(probs, temperature=temp, class_biases=biases)
            pred_idx = int(np.argmax(cal_probs))
            cm[actual_idx, pred_idx] += 1
            all_raw.append(probs)
            all_cal.append(cal_probs)
            all_true.append(actual_idx)

    if not all_true:
        print("[WARN] No validation images evaluated.")
        return 0

    raw_arr = np.array(all_raw, dtype=np.float32)
    cal_arr = np.array(all_cal, dtype=np.float32)
    true_arr = np.array(all_true, dtype=np.int32)
    preds_arr = np.argmax(cal_arr, axis=1)

    if float(np.std(raw_arr)) < 1e-4:
        print("[FAIL] Degenerate constant predictions detected!")
        return 4

    acc = float(np.mean(preds_arr == true_arr))
    ece_raw = compute_ece(raw_arr, true_arr)
    ece_cal = compute_ece(cal_arr, true_arr)
    nll_cal = compute_nll(cal_arr, true_arr)
    f1s = []
    safety_rec = None
    for c in range(num_classes):
        tp = cm[c, c]
        fp = np.sum(cm[:, c]) - tp
        fn = np.sum(cm[c, :]) - tp
        p = tp / (tp + fp) if (tp + fp) > 0 else 0.0
        r = tp / (tp + fn) if (tp + fn) > 0 else 0.0
        f1 = (2 * p * r / (p + r)) if (p + r) > 0 else 0.0
        f1s.append(f1)
        if any(tok in labels[c].lower() for tok in SAFETY_TOKENS) and (tp + fn) > 0:
            safety_rec = r if safety_rec is None else min(safety_rec, r)
        print(f"  {labels[c]:28s} | P={p:.3f} R={r:.3f} F1={f1:.3f} (n={tp+fn})")

    print(
        f"\nAccuracy: {acc*100:.2f}% | Macro-F1: {np.mean(f1s):.4f} | "
        f"NLL: {nll_cal:.4f} | ECE(raw->cal): {ece_raw:.4f} -> {ece_cal:.4f}"
        + (f" | SafetyRecall: {safety_rec:.4f}" if safety_rec is not None else "")
    )
    return 0


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--model", type=Path, default=DEFAULT_MODEL_PATH)
    parser.add_argument("--labels", type=Path, default=DEFAULT_LABELS_PATH)
    parser.add_argument("--val-dir", type=Path, default=DEFAULT_VAL_DIR)
    parser.add_argument("--norm-mode", type=str, default=None)
    parser.add_argument("--resize-mode", type=str, default=None)
    parser.add_argument("--tta", action="store_true", help="Enable horizontal-flip TTA during eval")
    args = parser.parse_args()
    sys.exit(verify_tflite(args.model, args.labels, args.val_dir, args.norm_mode, args.resize_mode, args.tta))


if __name__ == "__main__":
    main()
