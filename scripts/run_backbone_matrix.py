# scripts/run_backbone_matrix.py
"""Phase D GPU backbone & resolution matrix runner (Colab / cloud GPU recommended).

Runs train_nail_classifier.py -> calibrate_temperature.py -> verify_tflite.py
across multiple architectures, input sizes, and seeds against a fixed zero-overlap
benchmark CSV (default: datasets/all_nail_data_v2.csv), and writes a summary table.
"""
import argparse
import json
import subprocess
import sys
from pathlib import Path
import numpy as np


def run_cmd(cmd: list[str], cwd: Path):
    print(f"\n>>> {' '.join(cmd)}", flush=True)
    res = subprocess.run(cmd, cwd=str(cwd))
    if res.returncode != 0:
        raise RuntimeError(f"Command failed ({res.returncode}): {' '.join(cmd)}")


def main():
    parser = argparse.ArgumentParser(description="Run Phase D backbone/resolution comparison matrix")
    parser.add_argument("--data-csv", type=str, default="datasets/all_nail_data_v2.csv")
    parser.add_argument("--val-dir", type=str, default="datasets/split_v2/validation")
    parser.add_argument("--test-dir", type=str, default="datasets/split_v2/test")
    parser.add_argument("--output-root", type=str, default="datasets/phase_d_matrix")
    parser.add_argument(
        "--configs",
        type=str,
        default="mobilenet_v2:224,mobilenet_v2:256,mobilenet_v3_large:224,efficientnet_v2_b0:224,efficientnet_b0:224",
        help="Comma-separated <arch>:<img_size> pairs",
    )
    parser.add_argument("--seeds", type=str, default="42,102,202")
    parser.add_argument("--epochs", type=int, default=24)
    parser.add_argument("--stage1-epochs", type=int, default=8)
    parser.add_argument("--batch-size", type=int, default=32)
    parser.add_argument("--loss", type=str, default="focal")
    parser.add_argument("--safety-boost", type=float, default=1.65)
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()

    root = Path(__file__).resolve().parent.parent
    out_root = root / args.output_root if not Path(args.output_root).is_absolute() else Path(args.output_root)
    out_root.mkdir(parents=True, exist_ok=True)
    py = sys.executable

    pairs = []
    for tok in args.configs.split(","):
        tok = tok.strip()
        if not tok:
            continue
        arch, sz = tok.split(":")
        pairs.append((arch.strip(), int(sz.strip())))
    seeds = [int(s.strip()) for s in args.seeds.split(",") if s.strip()]

    results = []
    for arch, sz in pairs:
        run_metrics = []
        for seed in seeds:
            tag = f"{arch}_{sz}_s{seed}"
            run_dir = out_root / tag
            model_file = f"{tag}.tflite"
            train_cmd = [
                py, "model_training/train_nail_classifier.py",
                "--data_csv", args.data_csv,
                "--output_dir", str(run_dir),
                "--model_name", model_file,
                "--arch", arch,
                "--img_size", str(sz),
                "--resize_mode", "LETTERBOX",
                "--loss", args.loss,
                "--safety_boost", str(args.safety_boost),
                "--stage1_epochs", str(args.stage1_epochs),
                "--epochs", str(args.epochs),
                "--batch_size", str(args.batch_size),
                "--seed", str(seed),
                "--no_promote",
            ]
            cal_cmd = [
                py, "scripts/calibrate_temperature.py",
                "--model", str(run_dir / model_file),
                "--labels", str(run_dir / f"{tag}.txt"),
                "--cal-dir", args.val_dir,
                "--golden-dir", args.test_dir,
                "--resize-mode", "LETTERBOX",
                "--fit-vector-bias",
                "--tta",
                "--output", str(run_dir / f"{tag}_calibration.json"),
            ]
            if args.dry_run:
                print("[DRY-RUN]", " ".join(train_cmd))
                print("[DRY-RUN]", " ".join(cal_cmd))
                continue

            run_cmd(train_cmd, root)
            run_cmd(cal_cmd, root)

            cal_data = json.loads((run_dir / f"{tag}_calibration.json").read_text(encoding="utf-8"))
            gt = cal_data.get("golden_test", {})
            tr_meta_path = run_dir / f"{tag}_metrics.json"
            tr_meta = json.loads(tr_meta_path.read_text(encoding="utf-8")) if tr_meta_path.exists() else {}
            entry = {
                "tag": tag,
                "arch": arch,
                "img_size": sz,
                "seed": seed,
                "accuracy": gt.get("accuracy", 0.0),
                "macro_f1": gt.get("macro_f1", 0.0),
                "nll": gt.get("nll", 0.0),
                "ece": gt.get("ece", 0.0),
                "safety_recall": gt.get("safety_recall", 0.0),
                "tflite_mb": round(tr_meta.get("tflite_bytes", 0) / (1024 * 1024), 2),
                "max_abs_diff": tr_meta.get("tflite_max_abs_diff", None),
                "gate_passed": cal_data.get("gate_passed", False),
            }
            run_metrics.append(entry)
            results.append(entry)

        if run_metrics:
            print(
                f"\n[SUMMARY] {arch}@{sz} ({len(run_metrics)} seeds): "
                f"Macro-F1={np.mean([r['macro_f1'] for r in run_metrics]):.4f}±{np.std([r['macro_f1'] for r in run_metrics]):.4f}, "
                f"Acc={np.mean([r['accuracy'] for r in run_metrics]):.4f}, "
                f"SafetyRec={np.mean([r['safety_recall'] for r in run_metrics]):.4f}, "
                f"ECE={np.mean([r['ece'] for r in run_metrics]):.4f}"
            )

    if not args.dry_run:
        summary_path = out_root / "matrix_summary.json"
        summary_path.write_text(json.dumps(results, indent=2), encoding="utf-8")
        print(f"\n[+] Saved matrix summary to {summary_path}")


if __name__ == "__main__":
    main()
