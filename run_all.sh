#!/usr/bin/env bash

# run_all.sh – End-to-end leakage-free pipeline for nail-disease model
set -e

function echo_step() {
    echo -e "\n=== $1 ==="
}

SCRIPT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
cd "$SCRIPT_DIR"

echo_step "Installing Python dependencies"
python3 -m pip install --upgrade pip
python3 -m pip install tensorflow pillow requests python-dotenv huggingface_hub numpy

echo_step "Downloading datasets"
python3 scripts/download_nail_datasets.py --dest datasets --include-laeni

echo_step "Pre-processing images (dHash grouped, letterbox, no leakage)"
python3 scripts/preprocess_nail_data.py \
    --datasets datasets \
    --output-dir datasets/split \
    --label_map app/src/main/assets/label_map.json \
    --img-size 224 \
    --resize-mode letterbox \
    --use-polygon-bbox \
    --aug-copies 0

echo_step "Training TensorFlow Lite model"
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

echo_step "Verifying contract and calibrating temperature + vector bias"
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

echo_step "Building Android app (Debug APK)"
if [[ -f ./gradlew ]]; then
    ./gradlew testDebugUnitTest assembleDebug
else
    gradle testDebugUnitTest assembleDebug
fi

echo_step "Pipeline completed successfully!"
