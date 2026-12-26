#!/usr/bin/env python3
"""Post-training temperature + optional vector-bias calibration & golden-set regression gate.

Sidecar output when --write-sidecar is passed:
  - <stem>_temp.txt: single float temperature T consumed by Android TFLiteClassifier
  - <stem>_calibration.json: ECE/NLL before & after, Macro-F1, per-class metrics,
    safety recall check (Acral_Lentiginous_Melanoma), optional class_biases,
    resize_mode, ood_max_prob_threshold, and recommended_thresholds.
"""
import argparse
import json
import math
import sys
from pathlib import Path

PROJECT_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_MODEL_PATH = PROJECT_ROOT / "app" / "src" / "main" / "assets" / "nail_classifier.tflite"
DEFAULT_LABELS_PATH = PROJECT_ROOT / "app" / "src" / "main" / "assets" / "nail_classifier.txt"
SAFETY_CLASS_TOKENS = ("melanoma", "acral")


def _safe_softmax(logits):
    mx = max(logits)
    exps = [math.exp(max(-60.0, min(60.0, v - mx))) for v in logits]
    s = sum(exps)
    if s <= 0.0 or not math.isfinite(s):
        return [1.0 / len(logits)] * len(logits)
    return [e / s for e in exps]


def scale_distribution(values, temperature, is_probabilities=True, class_biases=None):
    """Matches Android TFLiteClassifier.applyTemperatureAndBias():
      logit_i = ln(max(p_i, 1e-7)) / T + b_i -> stable softmax
    """
    t = float(temperature)
    if not math.isfinite(t) or t <= 0.0:
        t = 1.0
    use_bias = class_biases is not None and len(class_biases) == len(values)
    if is_probabilities:
        logits = [
            (math.log(max(1e-7, float(p))) / t) + (float(class_biases[i]) if use_bias else 0.0)
            for i, p in enumerate(values)
        ]
    else:
        logits = [
            (float(v) / t) + (float(class_biases[i]) if use_bias else 0.0)
            for i, v in enumerate(values)
        ]
    return _safe_softmax(logits)


def compute_nll(probs_list, labels):
    if not probs_list:
        return 0.0
    total = 0.0
    for probs, y in zip(probs_list, labels):
        p = max(1e-7, min(1.0, probs[y]))
        total -= math.log(p)
    return total / len(probs_list)


def compute_ece(probs_list, labels, n_bins=10):
    if not probs_list:
        return 0.0
    n = len(probs_list)
    bin_sums_conf = [0.0] * n_bins
    bin_sums_acc = [0.0] * n_bins
    bin_counts = [0] * n_bins
    for probs, y in zip(probs_list, labels):
        pred = max(range(len(probs)), key=lambda i: probs[i])
        conf = max(0.0, min(1.0, probs[pred]))
        idx = min(n_bins - 1, int(conf * n_bins))
        if conf == 1.0:
            idx = n_bins - 1
        bin_sums_conf[idx] += conf
        bin_sums_acc[idx] += 1.0 if pred == y else 0.0
        bin_counts[idx] += 1
    ece = 0.0
    for i in range(n_bins):
        if bin_counts[i] > 0:
            avg_conf = bin_sums_conf[i] / bin_counts[i]
            avg_acc = bin_sums_acc[i] / bin_counts[i]
            ece += (bin_counts[i] / n) * abs(avg_acc - avg_conf)
    return ece


def fit_temperature(raw_outputs, labels, is_probabilities=True, t_min=0.25, t_max=5.0, iterations=40):
    inv_phi = (math.sqrt(5.0) - 1.0) / 2.0

    def obj(t):
        scaled = [scale_distribution(row, t, is_probabilities=is_probabilities) for row in raw_outputs]
        return compute_nll(scaled, labels)

    a, b = t_min, t_max
    c = b - inv_phi * (b - a)
    d = a + inv_phi * (b - a)
    fc, fd = obj(c), obj(d)
    for _ in range(iterations):
        if fc < fd:
            b, d, fd = d, c, fc
            c = b - inv_phi * (b - a)
            fc = obj(c)
        else:
            a, c, fc = c, d, fd
            d = a + inv_phi * (b - a)
            fd = obj(d)
    best_t = (a + b) / 2.0
    if obj(best_t) >= obj(1.0) - 1e-6:
        return 1.0
    return round(best_t, 4)


def fit_class_biases(raw_outputs, labels, temperature, class_names, is_probabilities=True,
                     l2_reg=0.05, lr=0.15, steps=150):
    """Fits L2-regularized zero-mean per-class logit biases on calibration split via gradient descent."""
    k = len(class_names)
    n = len(labels)
    if k < 2 or n < k * 5:
        return [0.0] * k

    base_logits = [
        [
            (math.log(max(1e-7, float(v))) / temperature) if is_probabilities else (float(v) / temperature)
            for v in row
        ]
        for row in raw_outputs
    ]
    biases = [0.0] * k
    for _ in range(steps):
        grads = [0.0] * k
        for logits, y in zip(base_logits, labels):
            shifted = [logits[c] + biases[c] for c in range(k)]
            probs = _safe_softmax(shifted)
            for c in range(k):
                grads[c] += probs[c] - (1.0 if c == y else 0.0)
        for c in range(k):
            grads[c] = (grads[c] / n) + l2_reg * biases[c]
            biases[c] -= lr * grads[c]
        mean_b = sum(biases) / k
        biases = [b - mean_b for b in biases]

    return [round(max(-1.0, min(1.0, b)), 4) for b in biases]


def compute_metrics(probs_list, labels, class_names):
    k = len(class_names)
    cm = [[0] * k for _ in range(k)]
    correct = 0
    for probs, y in zip(probs_list, labels):
        pred = max(range(len(probs)), key=lambda i: probs[i])
        cm[y][pred] += 1
        if pred == y:
            correct += 1
    n = len(labels)
    per_class = {}
    f1s = []
    safety_recall = None
    for c in range(k):
        tp = cm[c][c]
        fp = sum(cm[r][c] for r in range(k)) - tp
        fn = sum(cm[c]) - tp
        support = sum(cm[c])
        prec = tp / (tp + fp) if (tp + fp) > 0 else 0.0
        rec = tp / (tp + fn) if (tp + fn) > 0 else 0.0
        f1 = (2.0 * prec * rec / (prec + rec)) if (prec + rec) > 0 else 0.0
        f1s.append(f1)
        name = class_names[c]
        per_class[name] = {
            "precision": round(prec, 4),
            "recall": round(rec, 4),
            "f1": round(f1, 4),
            "support": support,
        }
        if support > 0 and any(tok in name.lower() for tok in SAFETY_CLASS_TOKENS):
            safety_recall = rec if safety_recall is None else min(safety_recall, rec)

    return {
        "samples": n,
        "accuracy": round(correct / n, 4) if n > 0 else 0.0,
        "macro_f1": round(sum(f1s) / k, 4) if k > 0 else 0.0,
        "nll": round(compute_nll(probs_list, labels), 4),
        "ece": round(compute_ece(probs_list, labels), 4),
        "safety_recall": round(safety_recall, 4) if safety_recall is not None else None,
        "per_class": per_class,
        "confusion_matrix": cm,
    }


def recommend_thresholds(probs_list, labels, class_names):
    """Suggest per-class acceptance thresholds aiming for >=80% precision (or >=85% recall for safety classes)."""
    thresholds = {}
    candidates = [i * 0.02 for i in range(8, 45)]  # 0.16..0.88
    for c, name in enumerate(class_names):
        is_safety = any(tok in name.lower() for tok in SAFETY_CLASS_TOKENS)
        best_th = 0.20 if is_safety else (0.58 if "healthy" in name.lower() else 0.40)
        best_score = -1.0
        for th in candidates:
            tp = fp = fn = 0
            for probs, y in zip(probs_list, labels):
                if is_safety:
                    # Secondary alert rule matches Android: trigger safety if p[c] >= th
                    accepted = probs[c] >= th
                else:
                    pred = max(range(len(probs)), key=lambda i: probs[i])
                    accepted = (pred == c and probs[c] >= th)
                if accepted and y == c:
                    tp += 1
                elif accepted and y != c:
                    fp += 1
                elif not accepted and y == c:
                    fn += 1
            prec = tp / (tp + fp) if (tp + fp) > 0 else 0.0
            rec = tp / (tp + fn) if (tp + fn) > 0 else 0.0
            if is_safety:
                score = (1.0 if rec >= 0.85 else 0.0) + rec * 0.70 + prec * 0.30
            else:
                score = (1.0 if prec >= 0.80 else 0.0) + (2 * prec * rec / (prec + rec) if (prec + rec) > 0 else 0.0)
            if (tp + fn) > 0 and score > best_score:
                best_score = score
                best_th = round(th, 2)
        thresholds[name] = best_th
    return thresholds


def load_labels(path: Path):
    return [line.strip() for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]


def load_norm_mode(model_path: Path):
    norm_file = model_path.with_name(f"{model_path.stem}_norm.txt")
    if norm_file.exists():
        return norm_file.read_text(encoding="utf-8").strip().upper() or "MINUS_ONE_TO_ONE"
    return "MINUS_ONE_TO_ONE"


def resize_with_mode(img, target_w, target_h, resize_mode="CENTER_CROP"):
    from PIL import Image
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
            cw = int(h * dst_aspect)
            left = (w - cw) // 2
            img = img.crop((left, 0, left + cw, h))
        else:
            ch = int(w / dst_aspect)
            top = (h - ch) // 2
            img = img.crop((0, top, w, top + ch))
    return img.resize((target_w, target_h), Image.BILINEAR)


def run_tflite_dir(model_path: Path, labels_path: Path, data_dir: Path, resize_mode: str = "CENTER_CROP",
                   use_tta: bool = False):
    import numpy as np
    from PIL import Image
    import tensorflow as tf

    if not model_path.exists() or not labels_path.exists():
        raise FileNotFoundError(f"Missing model ({model_path}) or labels ({labels_path})")
    if not data_dir.exists():
        raise FileNotFoundError(f"Data directory not found: {data_dir}")

    labels = load_labels(labels_path)
    norm_mode = load_norm_mode(model_path)
    interpreter = tf.lite.Interpreter(model_path=str(model_path))
    interpreter.allocate_tensors()

    in_det = interpreter.get_input_details()[0]
    out_det = interpreter.get_output_details()[0]
    target_h, target_w = int(in_det["shape"][1]), int(in_det["shape"][2])
    num_classes = int(out_det["shape"][1])
    if num_classes < 2 or num_classes != len(labels):
        raise ValueError(f"Contract mismatch: output classes={num_classes}, labels={len(labels)}")

    class_to_idx = {lbl.lower(): i for i, lbl in enumerate(labels)}
    raw_outputs, y_true = [], []

    for cat_dir in sorted(d for d in data_dir.iterdir() if d.is_dir()):
        idx = class_to_idx.get(cat_dir.name.lower())
        if idx is None:
            print(f"[WARN] Skipping unknown folder: {cat_dir.name}")
            continue
        for img_path in sorted(cat_dir.iterdir()):
            if img_path.suffix.lower() not in {".jpg", ".jpeg", ".png", ".bmp", ".webp"}:
                continue
            img = Image.open(img_path).convert("RGB")
            img = resize_with_mode(img, target_w, target_h, resize_mode=resize_mode)
            if in_det["dtype"] == np.uint8:
                arr = np.expand_dims(np.array(img, dtype=np.uint8), axis=0)
            else:
                arr = np.array(img, dtype=np.float32)
                if norm_mode in ("ZERO_TO_ONE", "0_1"):
                    arr = arr / 255.0
                elif norm_mode in ("RAW_0_255", "0_255"):
                    pass
                else:
                    arr = (arr - 127.5) / 127.5
                arr = np.expand_dims(arr, axis=0)
            interpreter.set_tensor(in_det["index"], arr)
            interpreter.invoke()
            out = interpreter.get_tensor(out_det["index"])[0].copy()
            if use_tta:
                arr_flip = arr[:, :, ::-1, :].copy()
                interpreter.set_tensor(in_det["index"], arr_flip)
                interpreter.invoke()
                out_flip = interpreter.get_tensor(out_det["index"])[0]
                out = 0.55 * out + 0.45 * out_flip
            if not np.all(np.isfinite(out)):
                raise RuntimeError(f"Non-finite output on {img_path}")
            raw_outputs.append([float(v) for v in out])
            y_true.append(idx)

    if not raw_outputs:
        raise RuntimeError(f"No labeled images found under {data_dir}")

    is_prob = all(min(r) >= -1e-4 and abs(sum(r) - 1.0) <= 0.05 for r in raw_outputs[:min(20, len(raw_outputs))])
    return raw_outputs, y_true, labels, is_prob


def check_gates(metrics, min_acc, min_f1, min_safety_recall):
    failures = []
    if metrics["accuracy"] < min_acc:
        failures.append(f"accuracy {metrics['accuracy']:.4f} < {min_acc:.4f}")
    if metrics["macro_f1"] < min_f1:
        failures.append(f"macro_f1 {metrics['macro_f1']:.4f} < {min_f1:.4f}")
    if metrics["safety_recall"] is not None and metrics["safety_recall"] < min_safety_recall:
        failures.append(f"safety_recall {metrics['safety_recall']:.4f} < {min_safety_recall:.4f}")
    return failures


def run_self_test():
    classes = ["Acral_Lentiginous_Melanoma", "Healthy_Nail", "clubbing"]
    logits = [
        [4.5, 0.2, 0.1],
        [4.2, 0.4, 0.2],
        [0.1, 4.8, 0.3],
        [0.2, 4.4, 0.1],
        [0.3, 4.1, 0.2],
        [0.2, 0.3, 4.6],
        [0.1, 4.0, 0.4],
        [3.8, 0.5, 0.2],
    ]
    labels = [0, 0, 1, 1, 0, 2, 2, 0]
    before_probs = [_safe_softmax(r) for r in logits]
    t_opt = fit_temperature(logits, labels, is_probabilities=False)
    after_probs = [scale_distribution(r, t_opt, is_probabilities=False) for r in logits]
    m_before = compute_metrics(before_probs, labels, classes)
    m_after = compute_metrics(after_probs, labels, classes)
    assert t_opt > 1.0
    assert m_after["nll"] < m_before["nll"]
    assert m_after["ece"] < m_before["ece"]
    t_prob = fit_temperature(before_probs, labels, is_probabilities=True)
    assert abs(t_prob - t_opt) < 0.05
    gate_failures = check_gates(m_after, min_acc=0.50, min_f1=0.50, min_safety_recall=0.85)
    assert any("safety_recall" in f for f in gate_failures)
    recs = recommend_thresholds(after_probs, labels, classes)
    print(json.dumps({
        "self_test": "PASSED",
        "fitted_temperature": t_opt,
        "prob_mode_temperature": t_prob,
        "nll_before": m_before["nll"],
        "nll_after": m_after["nll"],
        "ece_before": m_before["ece"],
        "ece_after": m_after["ece"],
        "gate_failures_detected": gate_failures,
        "recommended_thresholds": recs,
    }, indent=2, ensure_ascii=False))
    return 0


def main():
    parser = argparse.ArgumentParser(description="Fit temperature/vector scaling and run golden-set gates.")
    parser.add_argument("--model", type=Path, default=DEFAULT_MODEL_PATH)
    parser.add_argument("--labels", type=Path, default=DEFAULT_LABELS_PATH)
    parser.add_argument("--cal-dir", type=Path, default=None)
    parser.add_argument("--golden-dir", type=Path, default=None)
    parser.add_argument("--logits-json", type=Path, default=None)
    parser.add_argument("--output", type=Path, default=None)
    parser.add_argument("--write-sidecar", action="store_true")
    parser.add_argument("--resize-mode", type=str, default="CENTER_CROP", choices=["CENTER_CROP", "LETTERBOX"])
    parser.add_argument("--fit-vector-bias", action="store_true", help="Fit L2-regularized per-class logit biases")
    parser.add_argument("--tta", action="store_true", help="Use H-flip TTA during calibration & golden eval")
    parser.add_argument("--min-accuracy", type=float, default=0.65)
    parser.add_argument("--min-macro-f1", type=float, default=0.60)
    parser.add_argument("--min-safety-recall", type=float, default=0.80)
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args()

    if args.self_test:
        sys.exit(run_self_test())

    if args.logits_json is not None:
        payload = json.loads(args.logits_json.read_text(encoding="utf-8"))
        classes = payload["classes"]
        labels = [int(y) for y in payload["labels"]]
        is_prob = "probs" in payload and "logits" not in payload
        raw_outputs = payload["probs"] if is_prob else payload["logits"]
    elif args.cal_dir is not None:
        raw_outputs, labels, classes, is_prob = run_tflite_dir(
            args.model, args.labels, args.cal_dir, resize_mode=args.resize_mode, use_tta=args.tta
        )
    else:
        print("Provide either --cal-dir <dir>, --logits-json <file>, or --self-test.", file=sys.stderr)
        sys.exit(2)

    before_probs = [scale_distribution(r, 1.0, is_probabilities=is_prob) for r in raw_outputs]
    t_opt = fit_temperature(raw_outputs, labels, is_probabilities=is_prob)
    temp_probs = [scale_distribution(r, t_opt, is_probabilities=is_prob) for r in raw_outputs]
    m_before = compute_metrics(before_probs, labels, classes)
    m_temp = compute_metrics(temp_probs, labels, classes)

    class_biases = None
    m_after = m_temp
    after_probs = temp_probs
    if args.fit_vector_bias:
        cand_biases = fit_class_biases(raw_outputs, labels, t_opt, classes, is_probabilities=is_prob)
        bias_probs = [scale_distribution(r, t_opt, is_probabilities=is_prob, class_biases=cand_biases) for r in raw_outputs]
        m_bias = compute_metrics(bias_probs, labels, classes)
        if m_bias["nll"] < m_temp["nll"] - 0.002 and m_bias["macro_f1"] >= m_temp["macro_f1"] - 0.005:
            class_biases = cand_biases
            after_probs = bias_probs
            m_after = m_bias

    thresholds = recommend_thresholds(after_probs, labels, classes)
    ood_prob_th = round(max(0.22, min(0.38, 1.8 / max(2, len(classes)))), 2)

    report = {
        "model": str(args.model.name),
        "input_space": "probabilities" if is_prob else "logits",
        "resize_mode": args.resize_mode,
        "tta": bool(args.tta),
        "temperature": t_opt,
        "class_biases": class_biases if class_biases is not None else [0.0] * len(classes),
        "ood_max_prob_threshold": ood_prob_th,
        "calibration_before": m_before,
        "calibration_after": m_after,
        "recommended_thresholds": thresholds,
    }

    failures = []
    if args.golden_dir is not None:
        g_raw, g_labels, g_classes, g_is_prob = run_tflite_dir(
            args.model, args.labels, args.golden_dir, resize_mode=args.resize_mode, use_tta=args.tta
        )
        assert g_classes == classes, "Golden set labels mismatch calibration set"
        g_before = [scale_distribution(r, 1.0, is_probabilities=g_is_prob) for r in g_raw]
        g_probs = [scale_distribution(r, t_opt, is_probabilities=g_is_prob, class_biases=class_biases) for r in g_raw]
        report["golden_before"] = compute_metrics(g_before, g_labels, g_classes)
        g_metrics = compute_metrics(g_probs, g_labels, g_classes)
        report["golden_test"] = g_metrics
        failures = check_gates(g_metrics, args.min_accuracy, args.min_macro_f1, args.min_safety_recall)
        report["gate_passed"] = len(failures) == 0
        report["gate_failures"] = failures

    if args.write_sidecar:
        stem = args.model.stem
        out_dir = args.model.parent
        temp_path = out_dir / f"{stem}_temp.txt"
        temp_path.write_text(f"{t_opt:.4f}\n", encoding="utf-8")
        cal_path = out_dir / f"{stem}_calibration.json"
        cal_path.write_text(json.dumps(report, indent=2, ensure_ascii=False), encoding="utf-8")
        print(f"[+] Saved sidecar temperature {t_opt:.4f} -> {temp_path}")
        print(f"[+] Saved calibration report -> {cal_path}")

    if args.output is not None:
        args.output.write_text(json.dumps(report, indent=2, ensure_ascii=False), encoding="utf-8")

    print(json.dumps(report, indent=2, ensure_ascii=False))
    if failures:
        print(f"[FAIL] Golden-set gate breached: {', '.join(failures)}", file=sys.stderr)
        sys.exit(3)


if __name__ == "__main__":
    main()
