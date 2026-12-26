# nail_camera (NailNutri)

## Overview
NailNutri captures nail images and auxiliary sensor signals (conjunctiva, PPG, LFA kit, sleep audio, voice), combining an on-device calibrated TensorFlow Lite classifier, computer-vision feature extraction, and optional Gemini / Gemma multimodal reasoning to provide health & nutrition screening guidance.

## End-to-End Leakage-Free Training Pipeline
The training workflow now supports:
- **`kattab-rama98/Nail_Disease_Segmented_Dataset`** (CC-BY-4.0, 7 classes with LabelMe polygon ROI annotations)
- Optional **`Laeni/FingerNail_disease_Dataset`** (Apache-2.0, `beau_lines`, `koilonychia`, `muehrckes_lines`)
- Optional Kaggle / ISIC / Roboflow mirrors (when API keys are provided in `.env`)

### Prerequisites
- **Python 3.10+**
- Packages:
```bash
pip install tensorflow pillow requests python-dotenv huggingface_hub numpy scipy scikit-learn
```
- **Android SDK** and JDK 17+ / Gradle for building and testing the app.

### Quick Start
```bash
chmod +x run_all.sh
./run_all.sh
```

Or run each step manually:
```bash
# 1. Download datasets (Hugging Face CC-BY-4.0 + optional Apache-2.0)
python3 scripts/download_nail_datasets.py --dest datasets --include-laeni

# 2. Preprocess (dHash near-duplicate grouping, LabelMe polygon bbox crop, letterbox square padding)
python3 scripts/preprocess_nail_data.py \
    --datasets datasets \
    --output-dir datasets/split \
    --label_map app/src/main/assets/label_map.json \
    --img-size 224 \
    --resize-mode letterbox \
    --use-polygon-bbox \
    --aug-copies 0

# 3. Train (honors `split` column, safety-aware weights, illumination aug, BN-frozen fine-tuning, Focal Loss)
python3 model_training/train_nail_classifier.py \
    --data_csv datasets/all_nail_data.csv \
    --output_dir app/src/main/assets \
    --model_name model_v3.tflite \
    --arch mobilenet_v2 \
    --img_size 224 \
    --resize_mode LETTERBOX \
    --loss focal \
    --safety_boost 1.65 \
    --epochs 20 \
    --batch_size 32

# 4. Verify contract/Macro-F1/ECE/SafetyRecall and fit temperature + vector bias sidecars
python3 scripts/verify_tflite.py \
    --model app/src/main/assets/model_v3.tflite \
    --labels app/src/main/assets/model_v3.txt \
    --val-dir datasets/split/validation \
    --tta

python3 scripts/calibrate_temperature.py \
    --model app/src/main/assets/model_v3.tflite \
    --labels app/src/main/assets/model_v3.txt \
    --cal-dir datasets/split/validation \
    --golden-dir datasets/split/test \
    --resize-mode LETTERBOX \
    --fit-vector-bias \
    --tta \
    --write-sidecar

# 5. Unit tests & Debug APK
./gradlew testDebugUnitTest assembleDebug
```

## Key Sidecar Assets (`app/src/main/assets/`)
- `model_version.txt`: active version (e.g., `v3`)
- `model_v3.tflite` / `model_v3.txt`: model binary and ordered class labels
- `model_v3_norm.txt`: input normalization (`MINUS_ONE_TO_ONE`, `ZERO_TO_ONE`, or `RAW_0_255`)
- `model_v3_temp.txt`: fitted temperature scalar
- `model_v3_calibration.json`: `temperature`, `class_biases`, `resize_mode`, `ood_max_prob_threshold`, `recommended_thresholds`, and golden-set metrics (all consumed by `ModelVersionProvider` and `TFLiteClassifier`)
- `nail_roi_v1.tflite` / `nail_roi_v1_metrics.json`: 1-stage `192×192` MobileNetV2-UNet nail ROI segmenter (`LETTERBOX`, `MINUS_ONE_TO_ONE`, FP16) consumed by `NailRoiDetector`

## Pending Cross-Machine Verification
See [docs/NEXT_MACHINE_CHECKLIST.md](docs/NEXT_MACHINE_CHECKLIST.md) for items blocked by this workstation's environment (JDK 17 / Android SDK 36 Gradle tests & device smoke tests, Colab/GPU Phase D backbone matrix, macOS/Xcode Phase E CoreML export, and `nail_roi_v1` / `Laeni` follow-ups).
