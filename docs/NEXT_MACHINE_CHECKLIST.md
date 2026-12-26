# 다른 환경 검증 및 후속 작업 체크리스트

최종 업데이트: 2026-12-26

로컬 Windows 환경(CPU 전용, RAM 7.7 GB, JDK 17·Android SDK·macOS/Xcode·`coremltools` 미설치)에서 실행하지 못한 검증 및 환경 제약 항목을 다른 컴퓨터/CI/Colab에서 바로 이어서 확인하기 위한 체크리스트입니다.

---

## 0. 현재 저장소 기준 상태 (완료 항목)
- **활성 분류기**: `app/src/main/assets/model_v3.tflite` (`4,560,092 B`, `mobilenet_v2`, 224px, `LETTERBOX`, `MINUS_ONE_TO_ONE`, `T=1.1146`, `ood_max_prob_threshold=0.26`, `model_version.txt = v3`)
  - `golden_test` (bbox, n=253): Acc `86.56%`, Macro-F1 `0.8575`, NLL `0.4289`, ECE `0.0279`, ALM Recall `98.08%` (argmax)
  - `strict_zero_overlap_test` (n=232): Acc `85.34%`, Macro-F1 `0.8410`, NLL `0.4584`, ECE `0.0249`, ALM Recall `97.87%` (`th=0.20` Healthy FP `14.71%`, `th=0.30` Healthy FP `8.82%`)
- **1단계 손톱 ROI 세그멘터**: `app/src/main/assets/nail_roi_v1.tflite` (`6,329,312 B`, FP16, `192×192`, `LETTERBOX`, `MINUS_ONE_TO_ONE`)
  - `split_v2/test` (n=221, ROI 완전 미학습): Pixel IoU `0.8667` (중앙값 `0.9175`), Dice `0.9198`, BBox IoU `0.8711` (`≥ 0.7`: `92.31%`), 폴백률 `0.45%`
  - FP16 오차 (Keras 대비 30장): `mean_diff = 0.00069`, `p99_diff = 0.01601`, `max_diff = 0.17780`
  - 2단계 파이프라인(`nail_roi_v1` → `model_v3`) 미크롭 평가:
    - `split/test` (n=253)*: Acc `83.00% → 86.17%`, Macro-F1 `0.8225 → 0.8557`, NLL `0.6029 → 0.4396`, `th=0.20` ALM Recall **`100.0%` (52/52)** (Healthy FP `14.29%`)
    - `split_v2/test` (n=224)*: Acc `86.16% → 90.18%`, Macro-F1 `0.8623 → 0.8998`, NLL `0.4819 → 0.3286`, `th=0.20` ALM Recall **`97.83%` (45/46)** (Healthy FP `15.62%`)
    - *교차 평가 주의*: `split/test`는 일부 ROI 학습 중복, `split_v2/test`는 일부 기존 `model_v3` 학습 중복이 있습니다. Phase D에서 동일 `split_v2` 기준 `model_v4`를 학습해 완전 미학습 기준을 일원화합니다.
- **흑색종 안전 임계값**: `NailClassifier.MELANOMA_SAFETY_ALERT_THRESHOLD = 0.20f` (단일 상수, `GeminiAnalyzer`/`GemmaAnalyzer` 공통 참조, 개인화 오프셋 `0.0f` 잠금).
- **문법·셀프테스트 완료**: 수정된 Python 스크립트 전부 `py_compile` 통과, `calibrate_temperature.py --self-test` 통과, `run_backbone_matrix.py --dry-run` 확인 완료.

---

## 1. JDK 17 + Android SDK 36 환경 (빌드 · 단위 테스트 · 실단말 검증)

**미실행 사유**: 기존 작업 PC에 JDK(`java`) 및 Android SDK 미설치 (`app/build.gradle.kts`: `jvmToolchain(17)`, `compileSdk = 36`, `targetSdk = 36`, `minSdk = 24`).

- [x] **단위 테스트 및 디버그 빌드 실행** (2026-12-26, OpenJDK 21.0.7 / Windows, **139/139 통과**, `assembleDebug` 성공)
  ```bash
  ./gradlew testDebugUnitTest assembleDebug
  ```
  - 초기 실행 시 실패 3건 수정 완료:
    - `NailFeatureExtractor.kt`: `isShinySelf`가 채도 높은 밝은 분홍색 손톱 픽셀까지 반사광으로 제외하던 문제 수정 (`gridS` 추가, `gridV > 0.95` 또는 `gridV > 0.85 && gridR > 195.0 && gridS < 0.18`)
    - `SymptomNutrientEngine.kt`: `privativeMarkers`에 `" 안"` 추가, Rule 5에 `"햇빛을 못"`/`"햇빛 못"`/`"햇볕을 못"`/`"햇볕 못"` 추가, `localBefore`의 `"안 "`/`"못 "` 매칭을 `endsWith`로 제한
- [x] **신규/보강 테스트 클래스 통과 확인** (16개 스위트 139개 테스트, 실패 0 / 오류 0 / 스킵 0)
  - `MultiFingerAggregatorTest` (5/5, `testSingleFingerMelanoma_neverDroppedByMajorityVote`)
  - `PersonalizationCalibratorTest` (5/5, `testSafetyProtectedMelanoma_immuneToFeedbackThresholds`)
  - `AccuracyRegressionTest` (35/35, `testVectorBiasCalibrationAndEntropy`, `testModelVersionProvider_parsesCalibrationJson`, `testResolveConditionThreshold_neverRaisesMelanoma`, `testHolisticEngine_ignoresInvalidAndWeightsConfidence`, `testGeminiFusion_forcesReferralOnMelanomaPrior`, `testPhaseC_koilonychiaAndMuehrckesMapping`, `testNailRoiDetector_largestComponentAndFallbacks`)
  - `KitReaderTest` (5/5, `testGuideCropAndSinglePixelSpeckleRejected`)
  - `VoiceNutrientAnalyzerTest` (17/17, `testAttachedAndPastTenseNegation`)
- [ ] **실단말 스모크 테스트** (`SM-A556S`, Android 17 / 2026-12-26)
  - [ ] `CameraScanScreen`: 실촬영 반사광(`> 0.18`) / 블러(`< 6.0`) 차단, `previewView.post` 기반 `ViewPort` 크롭 정렬, 매니큐어/비손톱 OOD 기각 육안 확인 (가드 로직 단말 스모크 통과: `glareRatio=1.000`, `sharpness=0.00`)
  - [x] `nail_roi_v1.tflite` + `model_v3.tflite` (3-crop TTA) 실단말 총 추론 지연(latency) 측정 및 메모리 누수/비트맵 recycle 점검 (`OnDeviceSmokeBenchmarkTest`, **2/2 통과**)
    - **중대 버그 수정**: 기존 `app/libs/*.jar`만으로는 네이티브 `.so` (`libtensorflowlite_jni.so` 등)가 APK에 포함되지 않아 실단말에서 두 모델 모두 로드 실패(`roiLoaded=false`, `clsLoaded=false`)하던 문제를 `org.tensorflow:tensorflow-lite:2.17.0` 및 `tensorflow-lite-gpu:2.17.0` AAR 의존성으로 교체해 해결
    - 로드 시간: `nail_roi_v1.tflite` `87 ms`, `model_v3.tflite` `81 ms`
    - `nail_roi_v1.tflite`: cold `318 ms`, warm avg `217.1 ms` (min `208`, max `270`, `areaRatio=0.210`, `fallback=false`)
    - `model_v3.tflite` (단일): cold `118 ms`, warm avg `53.7 ms` (min `49`, max `91`, top `Healthy_Nail 0.5727`)
    - **2단계 E2E (ROI + 3-crop TTA)**: avg **`398.3 ms`** (min `379`, max `491`)
    - **15회 반복 메모리 점검**: `nativeDeltaKB = +20.9 KB`, `javaDeltaKB = +24.5 KB`, `nativeNowMB = 92.93 MB` (누수/비트맵 오해제 없음)
  - [ ] `LfaScanScreen` / `AnemiaScanScreen` / `PpgScanScreen` / `SleepAudioScreen` 실촬영·마이크 육안 검증 (단말 가드 로직 스모크 통과: LFA 단일 픽셀 노이즈 기각, 결막 과노출 기각, PPG 30초 노이즈 SQI 기각, 수면 오디오 15초 무음 기각)
- [ ] **안전 임계값 정책 최종 점검**
  - 현재 `0.20f` 유지 권장(`split/test` 미크롭 ALM 재현율 `100%` 확인). 정상 오경보 피로를 줄이고자 할 때만 `NailClassifier.kt:496`과 `AccuracyRegressionTest.kt:73`의 `0.20f`를 `0.30f`로 함께 조정.

---

## 2. Colab / 클라우드 GPU 환경 (Phase D 백본·해상도 비교 & `model_v4` 확정)

**미실행 사유**: 기존 작업 PC는 CPU 전용(7.7 GB RAM, `mobilenet_v2@224` 약 27분, `nail_roi_v1` 약 74분 소요). `datasets/phase_d_matrix/` 미생성.

> `datasets/`와 `venv/`는 `.gitignore`에 제외되어 있으므로 새 환경에서 데이터셋을 다시 받고 `split_v2`를 생성해야 합니다.

- [ ] **환경 준비 및 엄격 Zero-Overlap `split_v2` 생성**
  ```bash
  pip install tensorflow pillow requests python-dotenv huggingface_hub numpy scipy scikit-learn
  python3 scripts/download_nail_datasets.py --dest datasets
  # kattab_segmented/Nail Disease Dataset.rar 압축 해제 및 images/<7클래스>/ 배치 후:
  python3 scripts/preprocess_nail_data.py \
      --datasets datasets \
      --source-filter kattab_segmented \
      --output-dir datasets/split_v2 \
      --csv-out datasets/all_nail_data_v2.csv \
      --label_map app/src/main/assets/label_map.json \
      --img-size 224 \
      --resize-mode letterbox \
      --use-polygon-bbox \
      --bbox-margin 0.12 \
      --dedup-hamming 4 \
      --preserve-raw-labels \
      --aug-copies 0
  ```
- [ ] **Phase D 백본·해상도 3-seed 비교 매트릭스 실행**
  ```bash
  python3 scripts/run_backbone_matrix.py \
      --data-csv datasets/all_nail_data_v2.csv \
      --val-dir datasets/split_v2/validation \
      --test-dir datasets/split_v2/test \
      --configs mobilenet_v2:224,mobilenet_v2:256,mobilenet_v3_large:224,efficientnet_v2_b0:224,efficientnet_b0:224 \
      --seeds 42,102,202
  ```
- [ ] **승격 기준(Gate) 확인**: `split_v2` 동일 미학습 셋 기준 Macro-F1 `+1.5%p` 이상(또는 미크롭 `+3.0%p` 이상), ALM 재현율 `≥ 97.0%`, ECE `≤ 0.05`, 모델 크기 `≤ 12 MB`, FP16 `max_abs_diff <= 0.02`.
- [ ] **실촬영 홀드아웃 셋 검증**: 스마트폰으로 직접 촬영한 동의 이미지 50~100장(정상/질환/매니큐어 OOD 포함) 별도 평가.
- [ ] **2단계 파이프라인 재평가** (신규 `model_v4` vs `nail_roi_v1`):
  ```bash
  python3 scripts/evaluate_roi_pipeline.py \
      --roi-model app/src/main/assets/nail_roi_v1.tflite \
      --cls-model <new_model_v4.tflite> \
      --labels <new_model_v4.txt> \
      --calibration <new_model_v4_calibration.json> \
      --split-csv datasets/all_nail_data_v2.csv \
      --raw-images-dir datasets/kattab_segmented/images
  ```

---

## 3. macOS / Xcode 환경 (Phase E iOS CoreML 변환 · 동등성 검증)

**미실행 사유**: Windows 환경으로 `coremltools` 및 macOS/Xcode 미지원 (`.mlpackage` / `.mlmodelc` 미생성). 현재 `ios/CoreMLNailClassifier.swift`는 번들에 `.mlmodelc`가 없으면 `nil`을 반환하고 CV(`NailFeatureExtractor.swift`)로 폴백합니다.

- [ ] **`coremltools` 설치 및 FP16 `.mlpackage` 변환**
  ```bash
  pip install coremltools tensorflow pillow numpy
  # 분류기 변환 (승격된 Keras 모델 필요)
  python3 scripts/export_coreml.py \
      --keras-model <model_vX.keras> \
      --labels app/src/main/assets/model_v3.txt \
      --calibration app/src/main/assets/model_v3_calibration.json \
      --mode classifier \
      --output ios/model_v3.mlpackage
  # ROI 세그멘터 변환
  python3 scripts/export_coreml.py \
      --keras-model <nail_roi_v1.keras> \
      --mode roi \
      --output ios/nail_roi_v1.mlpackage
  ```
- [ ] **Xcode 프로젝트 번들 추가 및 빌드**
  - `model_v3.mlpackage` (컴파일 시 `.mlmodelc`), `model_v3.txt`, `model_v3_calibration.json`을 앱 타깃 번들에 추가
  - `ios/CoreMLNailClassifier.swift`, `ios/NailClassifier.swift` 컴파일 및 경고/오류 확인 (현재 Windows 환경에서 `swiftc` 미설치로 미검증)
- [ ] **크로스플랫폼 정합성 테스트**: 골든 이미지 50장에 대해 Android(TFLite) vs iOS(CoreML) 클래스별 확률 최대 편차 `≤ 0.02`, top-1 일치율 `≥ 98%` 확인.

---

## 4. 모델·데이터 후속 최적화 여지 (선택)
- [ ] **`nail_roi_v1.tflite` 경량화**: 현재 `6.33 MB` (계획 추정치 `1.5~3 MB` 초과). `model_training/train_nail_roi.py` 디코더의 표준 `Conv2D(3x3)`를 `SeparableConv2D`로 교체하거나 `alpha=0.35` 적용 후 IoU/지연 재측정.
- [ ] **Phase C 9클래스 확장 시 주의 (`Laeni/FingerNail_disease_Dataset`, Apache-2.0)**:
  - `beau_lines` (1,097장): `kattab`과 **실제 비숫자 stem 중복 526건** (`dHash<=4` 242건) — 반드시 중복 제거/병합 후 사용.
  - `koilonychia` (1,176장, 평균 200×204px): 고유 그룹 **`274`개** (4.3배 중복).
  - `muehrckes_lines` (1,282장, 평균 186×198px): 고유 그룹 **`163`개** (7.9배 중복).
  - `preprocess_nail_data.py`는 `--keep-one-per-group` 및 패치된 `canonical_stem()`을 사용해 누수를 차단할 것.
  - 기존 7클래스(`ALM` 재현율 포함) 성능 하락 여부를 2-트랙 평가로 반드시 확인.
- [ ] **외부 임상 데이터 추가**: `Terrys_Nail`(F1 `0.7500`), `Healthy_Nail`(F1 `0.7714`), `Beaus_Line`(F1 `0.8302`) 보강, 다양한 피부톤(Fitzpatrick I–VI), 네일아트/매니큐어(OOD), `Onychomycosis`/양성 `Melanonychia`. (`qingchenXu`·`Jihee-B` NC 합성 데이터는 계속 배제)
