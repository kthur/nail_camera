import SwiftUI
import AVFoundation

final class PPGCameraController: NSObject, ObservableObject, AVCaptureVideoDataOutputSampleBufferDelegate {
    @Published var isMeasuring = false
    @Published var isFingerDetected = false
    @Published var permissionDenied = false
    @Published var progress: Float = 0.0
    @Published var waveformPoints: [CGFloat] = Array(repeating: 90.0, count: 60)
    @Published var statusMessage: String = "후면 카메라와 플래시 렌즈에 검지 손가락 끝을 대주세요"
    @Published var errorMessage: String?

    private let targetDurationMs: Int64 = 15_000
    private let maxMissedFrames = 15
    private let waveformCapacity = 60

    private let session = AVCaptureSession()
    private let videoOutput = AVCaptureVideoDataOutput()
    private let sessionQueue = DispatchQueue(label: "com.nailnutri.ppg.session")
    private let sampleQueue = DispatchQueue(label: "com.nailnutri.ppg.sample")

    private var activeDevice: AVCaptureDevice?
    private var isConfigured = false
    private var measuringActive = false
    private var hasCompleted = false
    private var missedFingerFrames = 0
    private var measurementStartMs: Int64?
    private var redSignalBuffer: [Double] = []
    private var timeStampsMs: [Int64] = []
    private var onComplete: ((NailAnalysisResult) -> Void)?

    deinit {
        measuringActive = false
        hasCompleted = true
        if let device = activeDevice, device.hasTorch {
            try? device.lockForConfiguration()
            device.torchMode = .off
            device.unlockForConfiguration()
        }
        if session.isRunning {
            session.stopRunning()
        }
    }

    func startMeasurement(onComplete: @escaping (NailAnalysisResult) -> Void) {
        self.onComplete = onComplete
        self.errorMessage = nil
        self.permissionDenied = false

        switch AVCaptureDevice.authorizationStatus(for: .video) {
        case .authorized:
            beginSessionAndMeasure()
        case .notDetermined:
            AVCaptureDevice.requestAccess(for: .video) { [weak self] granted in
                DispatchQueue.main.async {
                    guard let self = self else { return }
                    if granted {
                        self.beginSessionAndMeasure()
                    } else {
                        self.permissionDenied = true
                        self.statusMessage = "카메라 권한이 필요합니다"
                    }
                }
            }
        default:
            permissionDenied = true
            statusMessage = "설정에서 카메라 권한을 허용해 주세요"
        }
    }

    func stopCapture() {
        sampleQueue.async { [weak self] in
            guard let self = self else { return }
            self.measuringActive = false
            self.hasCompleted = true
        }
        sessionQueue.async { [weak self] in
            guard let self = self else { return }
            self.setTorch(enabled: false)
            if self.session.isRunning {
                self.session.stopRunning()
            }
        }
        DispatchQueue.main.async { [weak self] in
            self?.isMeasuring = false
        }
    }

    private func beginSessionAndMeasure() {
        sampleQueue.async { [weak self] in
            guard let self = self else { return }
            self.redSignalBuffer.removeAll(keepingCapacity: true)
            self.timeStampsMs.removeAll(keepingCapacity: true)
            self.measurementStartMs = nil
            self.missedFingerFrames = 0
            self.hasCompleted = false
            self.measuringActive = true
        }

        DispatchQueue.main.async { [weak self] in
            guard let self = self else { return }
            self.isMeasuring = true
            self.isFingerDetected = false
            self.progress = 0.0
            self.waveformPoints = Array(repeating: 90.0, count: self.waveformCapacity)
            self.statusMessage = "후면 카메라와 플래시 렌즈에 손가락 끝을 밀착해 주세요"
        }

        sessionQueue.async { [weak self] in
            guard let self = self else { return }
            if !self.isConfigured {
                guard self.configureSession() else { return }
                self.isConfigured = true
            }
            if !self.session.isRunning {
                self.session.startRunning()
            }
            self.setTorch(enabled: true)
        }
    }

    private func configureSession() -> Bool {
        session.beginConfiguration()
        defer { session.commitConfiguration() }

        if session.canSetSessionPreset(.vga640x480) {
            session.sessionPreset = .vga640x480
        }

        guard let device = AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: .back) else {
            DispatchQueue.main.async { [weak self] in
                self?.errorMessage = "후면 카메라를 찾을 수 없습니다."
                self?.isMeasuring = false
            }
            return false
        }
        activeDevice = device

        do {
            let input = try AVCaptureDeviceInput(device: device)
            if session.canAddInput(input) {
                session.addInput(input)
            } else {
                DispatchQueue.main.async { [weak self] in
                    self?.errorMessage = "카메라 입력을 추가할 수 없습니다."
                    self?.isMeasuring = false
                }
                return false
            }

            videoOutput.videoSettings = [
                kCVPixelFormatType_32BGRA as String: Int(kCVPixelFormatType_32BGRA)
            ]
            videoOutput.alwaysDiscardsLateVideoFrames = true
            videoOutput.setSampleBufferDelegate(self, queue: sampleQueue)

            if session.canAddOutput(videoOutput) {
                session.addOutput(videoOutput)
            } else {
                DispatchQueue.main.async { [weak self] in
                    self?.errorMessage = "비디오 프레임 출력을 추가할 수 없습니다."
                    self?.isMeasuring = false
                }
                return false
            }

            if device.isFocusModeSupported(.locked) || device.isExposureModeSupported(.continuousAutoExposure) {
                try device.lockForConfiguration()
                if device.activeFormat.videoSupportedFrameRateRanges.contains(where: { $0.minFrameRate <= 30 && $0.maxFrameRate >= 30 }) {
                    device.activeVideoMinFrameDuration = CMTime(value: 1, timescale: 30)
                    device.activeVideoMaxFrameDuration = CMTime(value: 1, timescale: 30)
                }
                device.unlockForConfiguration()
            }
            return true
        } catch {
            DispatchQueue.main.async { [weak self] in
                self?.errorMessage = "카메라 설정 실패: \(error.localizedDescription)"
                self?.isMeasuring = false
            }
            return false
        }
    }

    private func setTorch(enabled: Bool) {
        guard let device = activeDevice, device.hasTorch else { return }
        do {
            try device.lockForConfiguration()
            if enabled {
                let level = min(0.8, AVCaptureDevice.maxAvailableTorchLevel)
                try device.setTorchModeOn(level: level)
            } else {
                device.torchMode = .off
            }
            device.unlockForConfiguration()
        } catch {
            // Continue gracefully if torch cannot be toggled on simulator/restricted hardware
        }
    }

    func captureOutput(_ output: AVCaptureOutput, didOutput sampleBuffer: CMSampleBuffer, from connection: AVCaptureConnection) {
        guard measuringActive, !hasCompleted,
              let pixelBuffer = CMSampleBufferGetImageBuffer(sampleBuffer) else {
            return
        }

        CVPixelBufferLockBaseAddress(pixelBuffer, .readOnly)
        defer { CVPixelBufferUnlockBaseAddress(pixelBuffer, .readOnly) }

        guard let rawBase = CVPixelBufferGetBaseAddress(pixelBuffer) else { return }
        let ptr = rawBase.assumingMemoryBound(to: UInt8.self)
        let width = CVPixelBufferGetWidth(pixelBuffer)
        let height = CVPixelBufferGetHeight(pixelBuffer)
        let bytesPerRow = CVPixelBufferGetBytesPerRow(pixelBuffer)
        guard width > 0, height > 0 else { return }

        // Sample center 30% x 30% ROI in BGRA format
        let startX = Int(Double(width) * 0.35)
        let endX = Int(Double(width) * 0.65)
        let startY = Int(Double(height) * 0.35)
        let endY = Int(Double(height) * 0.65)

        var rSum = 0.0
        var gSum = 0.0
        var bSum = 0.0
        var count = 0

        var y = startY
        while y < endY {
            let rowBase = y * bytesPerRow
            var x = startX
            while x < endX {
                let offset = rowBase + x * 4
                bSum += Double(ptr[offset])
                gSum += Double(ptr[offset + 1])
                rSum += Double(ptr[offset + 2])
                count += 1
                x += 2
            }
            y += 2
        }

        guard count > 0 else { return }
        let avgR = rSum / Double(count)
        let avgG = gSum / Double(count)
        let avgB = bSum / Double(count)

        // Ratio-based finger contact detection matching Android PpgScanScreen
        let detected = avgR > 100.0 && avgR > avgG * 1.4 && avgR > avgB * 1.4
        if !detected {
            missedFingerFrames += 1
            if missedFingerFrames >= maxMissedFrames {
                redSignalBuffer.removeAll(keepingCapacity: true)
                timeStampsMs.removeAll(keepingCapacity: true)
                measurementStartMs = nil
                DispatchQueue.main.async { [weak self] in
                    self?.isFingerDetected = false
                    self?.progress = 0.0
                    self?.statusMessage = "후면 카메라와 플래시 렌즈에 손가락 끝을 밀착해 주세요"
                }
            }
            return
        }

        missedFingerFrames = 0
        let ptsSec = CMTimeGetSeconds(CMSampleBufferGetPresentationTimeStamp(sampleBuffer))
        let tsMs = ptsSec.isFinite ? Int64(ptsSec * 1000.0) : Int64(Date().timeIntervalSince1970 * 1000.0)

        if measurementStartMs == nil {
            measurementStartMs = tsMs
        }
        guard let startMs = measurementStartMs else { return }

        // Motion-resilient chromaticity signal matching Android PpgScanScreen
        let colorSum = avgR + avgG + avgB
        let signal = colorSum > 1.0 ? ((avgR / colorSum) * 255.0 - (avgG / colorSum) * 180.0) : avgR

        redSignalBuffer.append(signal)
        timeStampsMs.append(tsMs)

        let elapsedMs = max(0, tsMs - startMs)
        let newProgress = min(1.0, Float(elapsedMs) / Float(targetDurationMs))

        // Build normalized live waveform from recent buffer window
        let recent = Array(redSignalBuffer.suffix(waveformCapacity))
        let minVal = recent.min() ?? signal
        let maxVal = recent.max() ?? signal
        let span = max(0.05, maxVal - minVal)
        let points: [CGFloat] = recent.map { sample in
            let norm = (sample - minVal) / span
            return CGFloat(155.0 - norm * 130.0)
        }

        DispatchQueue.main.async { [weak self] in
            guard let self = self else { return }
            self.isFingerDetected = true
            self.progress = newProgress
            self.waveformPoints = points.count >= 2 ? points : self.waveformPoints
            self.statusMessage = "손가락을 움직이지 말고 유지해 주세요 (\(Int(newProgress * 100))%)"
        }

        if elapsedMs >= targetDurationMs && redSignalBuffer.count >= 120 {
            hasCompleted = true
            measuringActive = false
            let signalSnapshot = redSignalBuffer
            let tsSnapshot = timeStampsMs
            let callback = onComplete

            sessionQueue.async { [weak self] in
                guard let self = self else { return }
                self.setTorch(enabled: false)
                if self.session.isRunning {
                    self.session.stopRunning()
                }
            }

            DispatchQueue.global(qos: .userInitiated).async {
                let result = PPGAnalyzer.analyzePPG(
                    redMeanBuffer: signalSnapshot,
                    timeStamps: tsSnapshot,
                    imagePath: "ios_ppg.png"
                )
                DispatchQueue.main.async { [weak self] in
                    self?.isMeasuring = false
                    callback?(result)
                }
            }
        }
    }
}

struct PpgScanView: View {
    @Environment(\.presentationMode) var presentationMode
    @ObservedObject var repository: DataRepository
    var onAnalysisComplete: (String) -> Void

    @StateObject private var controller = PPGCameraController()

    var body: some View {
        VStack(spacing: 24) {
            HStack {
                Button(action: {
                    controller.stopCapture()
                    self.presentationMode.wrappedValue.dismiss()
                }) {
                    Image(systemName: "chevron.left").foregroundColor(.white)
                    Text("이전").foregroundColor(.white)
                }
                Spacer()
                Text("실시간 PPG 혈류 진단").bold().foregroundColor(.white)
                Spacer()
            }
            .padding()

            Spacer()

            Text(controller.statusMessage)
                .font(.headline)
                .foregroundColor(controller.isFingerDetected ? Color(red: 0.2, green: 0.83, blue: 0.6) : .white)
                .multilineTextAlignment(.center)
                .padding(.horizontal)

            if let err = controller.errorMessage {
                Text(err)
                    .font(.caption)
                    .foregroundColor(.red)
                    .multilineTextAlignment(.center)
                    .padding(.horizontal)
            }

            // Live pulse waveform graph from real AVFoundation frames
            ZStack {
                RoundedRectangle(cornerRadius: 16)
                    .fill(Color(red: 0.12, green: 0.16, blue: 0.23))
                    .frame(height: 180)

                GeometryReader { geo in
                    Path { path in
                        let pts = controller.waveformPoints
                        guard pts.count > 1 else { return }
                        path.move(to: CGPoint(x: 0, y: min(max(pts[0], 10), geo.size.height - 10)))
                        let stepX = geo.size.width / CGFloat(pts.count - 1)

                        for idx in 1..<pts.count {
                            let clampedY = min(max(pts[idx], 10), geo.size.height - 10)
                            path.addLine(to: CGPoint(x: CGFloat(idx) * stepX, y: clampedY))
                        }
                    }
                    .stroke(Color(red: 0.2, green: 0.83, blue: 0.6), lineWidth: 3)
                }
                .frame(height: 180)
                .padding(.horizontal, 8)
            }
            .padding()

            if controller.isMeasuring {
                VStack(spacing: 12) {
                    ProgressView(value: controller.progress)
                        .progressViewStyle(LinearProgressViewStyle(tint: Color(red: 0.2, green: 0.83, blue: 0.6)))
                        .padding(.horizontal)
                    Text("혈류 파형 수집 중: \(Int(controller.progress * 100))% (15초)")
                        .foregroundColor(.white.opacity(0.8))
                    Button(action: {
                        controller.stopCapture()
                    }) {
                        Text("측정 중단")
                            .font(.subheadline)
                            .foregroundColor(.white.opacity(0.8))
                            .padding(.vertical, 8)
                            .padding(.horizontal, 20)
                            .background(Color.white.opacity(0.12))
                            .cornerRadius(8)
                    }
                }
            } else {
                Button(action: {
                    controller.startMeasurement { result in
                        repository.saveResult(result)
                        self.presentationMode.wrappedValue.dismiss()
                        onAnalysisComplete(result.id)
                    }
                }) {
                    Text(controller.permissionDenied ? "권한 재요청" : "측정 시작하기")
                        .bold()
                        .padding()
                        .frame(maxWidth: .infinity)
                        .background(Color(red: 0.2, green: 0.83, blue: 0.6))
                        .foregroundColor(.white)
                        .cornerRadius(12)
                }
                .padding()
            }

            Spacer()
        }
        .background(Color(red: 0.06, green: 0.09, blue: 0.16).edgesIgnoringSafeArea(.all))
        .navigationBarHidden(true)
        .onDisappear {
            controller.stopCapture()
        }
    }
}
