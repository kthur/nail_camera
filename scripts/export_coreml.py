# scripts/export_coreml.py
"""Phase E CoreML exporter (run on macOS/Linux with `pip install coremltools`).

Converts a promoted Keras classifier (or Nail ROI segmenter) into an FP16
CoreML `.mlpackage` with normalization metadata matching Android TFLite:
- Classifier: RGB [0..255] -> [-1, 1] (`scale=1/127.5, bias=[-1,-1,-1]`), LETTERBOX 128 padding.
- ROI model:  RGB [0..255] -> [-1, 1], output sigmoid mask (192x192x1).
"""
import argparse
import json
import sys
from pathlib import Path


def main():
    parser = argparse.ArgumentParser(description="Convert Keras NailNutri model to FP16 CoreML .mlpackage")
    parser.add_argument("--keras-model", type=str, required=True, help="Path to .keras model file")
    parser.add_argument("--output", type=str, required=True, help="Output .mlpackage path")
    parser.add_argument("--labels", type=str, default="", help="Optional class labels txt (for classifier)")
    parser.add_argument("--calibration", type=str, default="", help="Optional calibration json to bundle metadata")
    parser.add_argument("--mode", type=str, default="classifier", choices=["classifier", "roi"])
    args = parser.parse_args()

    try:
        import coremltools as ct
    except ImportError:
        print(
            "[!] `coremltools` is not installed in this environment.\n"
            "    Install on macOS/Linux (Python 3.10-3.12): pip install coremltools\n"
            "    Then re-run this script with --keras-model and --output.",
            file=sys.stderr,
        )
        return 2

    import tensorflow as tf
    model_path = Path(args.keras_model)
    out_path = Path(args.output)
    out_path.parent.mkdir(parents=True, exist_ok=True)

    custom_objects = {}
    if args.mode == "roi":
        # Lightweight load without compiling custom training losses
        keras_model = tf.keras.models.load_model(str(model_path), compile=False)
    else:
        keras_model = tf.keras.models.load_model(str(model_path), compile=False, custom_objects=custom_objects)

    in_shape = keras_model.input_shape
    h, w = int(in_shape[1]), int(in_shape[2])
    print(f"[*] Converting {model_path} (input {h}x{w}x3, mode={args.mode}) -> {out_path}")

    image_input = ct.ImageType(
        name="image",
        shape=(1, h, w, 3),
        scale=1.0 / 127.5,
        bias=[-1.0, -1.0, -1.0],
        color_layout=ct.colorlayout.RGB,
    )

    convert_kwargs = {
        "inputs": [image_input],
        "compute_precision": ct.precision.FLOAT16,
        "minimum_deployment_target": ct.target.iOS16,
    }
    if args.mode == "classifier" and args.labels:
        labels = [l.strip() for l in Path(args.labels).read_text(encoding="utf-8").splitlines() if l.strip()]
        convert_kwargs["classifier_config"] = ct.ClassifierConfig(labels)

    mlmodel = ct.convert(keras_model, **convert_kwargs)
    mlmodel.author = "NailNutri"
    mlmodel.short_description = (
        "NailNutri 1-stage Nail ROI binary segmenter (LETTERBOX, [-1,1])"
        if args.mode == "roi"
        else "NailNutri nail condition classifier (LETTERBOX, [-1,1], screening reference only)"
    )

    if args.calibration and Path(args.calibration).exists():
        cal = json.loads(Path(args.calibration).read_text(encoding="utf-8"))
        for k in ("temperature", "resize_mode", "ood_max_prob_threshold"):
            if k in cal:
                mlmodel.user_defined_metadata[k] = str(cal[k])
        if "class_biases" in cal:
            mlmodel.user_defined_metadata["class_biases"] = json.dumps(cal["class_biases"])
        if "recommended_thresholds" in cal:
            mlmodel.user_defined_metadata["recommended_thresholds"] = json.dumps(cal["recommended_thresholds"])

    mlmodel.save(str(out_path))
    print(f"[+] Saved CoreML package to {out_path}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
