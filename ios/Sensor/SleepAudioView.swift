import SwiftUI
import AVFoundation

final class SleepAudioRecorderController: ObservableObject {
    @Published var isRecording = false
    @Published var isAnalyzing = false
    @Published var elapsedSeconds = 0
    @Published var remainingSeconds = 15
    @Published var decibel: Float = 30.0
    @Published var levelBars: [CGFloat] = Array(repeating: 10.0, count: 15)
    @Published var permissionDenied = false
    @Published var errorMessage: String?

    private let targetSampleRate: Double = Double(SleepAudioAnalyzer.defaultSampleRate)
    private let defaultDurationSec = 15

    private let audioEngine = AVAudioEngine()
    private let bufferQueue = DispatchQueue(label: "com.nailnutri.sleep.audio")
    private var samples: [Int16] = []
    private var actualSampleRate: Int = SleepAudioAnalyzer.defaultSampleRate
    private var recordingActive = false
    private var finishScheduled = false
    private var timer: Timer?
    private var onComplete: ((NailAnalysisResult) -> Void)?

    deinit {
        timer?.invalidate()
        timer = nil
        recordingActive = false
        finishScheduled = true
        teardownAudioEngine()
    }

    func start(onComplete: @escaping (NailAnalysisResult) -> Void) {
        self.onComplete = onComplete
        self.errorMessage = nil
        self.permissionDenied = false

        AVAudioSession.sharedInstance().requestRecordPermission { [weak self] granted in
            DispatchQueue.main.async {
                guard let self = self else { return }
                if granted {
                    self.beginRecording()
                } else {
                    self.permissionDenied = true
                    self.errorMessage = "마이크 접근 권한이 필요합니다. 설정에서 허용해 주세요."
                }
            }
        }
    }

    func stopAndAnalyze() {
        timer?.invalidate()
        timer = nil

        var shouldFinish = false
        bufferQueue.sync {
            if !finishScheduled && recordingActive {
                finishScheduled = true
                recordingActive = false
                shouldFinish = true
            }
        }
        guard shouldFinish else { return }

        teardownAudioEngine()

        DispatchQueue.main.async { [weak self] in
            self?.isRecording = false
            self?.isAnalyzing = true
        }

        let snapshot: ([Int16], Int) = bufferQueue.sync {
            (self.samples, self.actualSampleRate)
        }
        let callback = self.onComplete

        DispatchQueue.global(qos: .userInitiated).async {
            let result = SleepAudioAnalyzer.analyzeAudioBuffer(
                audioSamples: snapshot.0,
                imagePath: "ios_sleep_snore.wav",
                sampleRate: snapshot.1
            )
            DispatchQueue.main.async { [weak self] in
                self?.isAnalyzing = false
                callback?(result)
            }
        }
    }

    func cancel() {
        timer?.invalidate()
        timer = nil
        bufferQueue.sync {
            recordingActive = false
            finishScheduled = true
        }
        teardownAudioEngine()
        DispatchQueue.main.async { [weak self] in
            self?.isRecording = false
            self?.isAnalyzing = false
        }
    }

    private func beginRecording() {
        do {
            let session = AVAudioSession.sharedInstance()
            try session.setCategory(.record, mode: .measurement, options: [])
            try session.setActive(true)
        } catch {
            errorMessage = "오디오 세션 활성화 실패: \(error.localizedDescription)"
            return
        }

        let inputNode = audioEngine.inputNode
        let inputFormat = inputNode.outputFormat(forBus: 0)
        guard inputFormat.sampleRate > 0, inputFormat.channelCount > 0 else {
            errorMessage = "사용 가능한 마이크 입력 포맷을 감지하지 못했습니다."
            try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
            return
        }

        let targetFormat = AVAudioFormat(
            commonFormat: .pcmFormatInt16,
            sampleRate: targetSampleRate,
            channels: 1,
            interleaved: true
        )
        let converter = targetFormat.flatMap { AVAudioConverter(from: inputFormat, to: $0) }
        let captureRate = (converter != nil) ? Int(targetSampleRate) : Int(inputFormat.sampleRate)

        bufferQueue.sync {
            self.samples.removeAll(keepingCapacity: true)
            self.actualSampleRate = captureRate
            self.recordingActive = true
            self.finishScheduled = false
        }

        inputNode.removeTap(onBus: 0)
        inputNode.installTap(onBus: 0, bufferSize: 1024, format: inputFormat) { [weak self] buffer, _ in
            guard let self = self else { return }
            self.bufferQueue.async {
                guard self.recordingActive else { return }
                let chunk: [Int16]
                if let converter = converter, let targetFormat = targetFormat {
                    chunk = Self.convertToInt16(buffer: buffer, converter: converter, targetFormat: targetFormat)
                } else {
                    chunk = Self.extractFloatChannelAsInt16(buffer: buffer)
                }
                guard !chunk.isEmpty else { return }
                self.samples.append(contentsOf: chunk)

                var sumSq = 0.0
                for s in chunk {
                    let v = Double(s)
                    sumSq += v * v
                }
                let rms = sqrt(sumSq / Double(chunk.count))
                let db = Float(max(10.0, min(100.0, 20.0 * log10(rms + 1e-5))))
                let barHeight = CGFloat(max(10.0, min(150.0, (db - 15.0) * 2.2)))

                DispatchQueue.main.async { [weak self] in
                    guard let self = self, self.isRecording else { return }
                    self.decibel = db
                    if !self.levelBars.isEmpty {
                        self.levelBars.removeFirst()
                    }
                    self.levelBars.append(barHeight)
                }
            }
        }

        do {
            audioEngine.prepare()
            try audioEngine.start()
        } catch {
            inputNode.removeTap(onBus: 0)
            errorMessage = "녹음 엔진 시작 실패: \(error.localizedDescription)"
            return
        }

        elapsedSeconds = 0
        remainingSeconds = defaultDurationSec
        levelBars = Array(repeating: 10.0, count: 15)
        isRecording = true

        timer?.invalidate()
        timer = Timer.scheduledTimer(withTimeInterval: 1.0, repeats: true) { [weak self] _ in
            guard let self = self, self.isRecording else { return }
            self.elapsedSeconds += 1
            self.remainingSeconds = max(0, self.defaultDurationSec - self.elapsedSeconds)
            if self.remainingSeconds <= 0 {
                self.stopAndAnalyze()
            }
        }
    }

    private func teardownAudioEngine() {
        audioEngine.inputNode.removeTap(onBus: 0)
        if audioEngine.isRunning {
            audioEngine.stop()
        }
        try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
    }

    private static func convertToInt16(
        buffer: AVAudioPCMBuffer,
        converter: AVAudioConverter,
        targetFormat: AVAudioFormat
    ) -> [Int16] {
        let ratio = targetFormat.sampleRate / max(1.0, buffer.format.sampleRate)
        let outCap = AVAudioFrameCount(Double(buffer.frameLength) * ratio + 64.0)
        guard let outBuffer = AVAudioPCMBuffer(pcmFormat: targetFormat, frameCapacity: outCap) else {
            return []
        }

        var didSupply = false
        var error: NSError?
        let status = converter.convert(to: outBuffer, error: &error) { _, outStatus in
            if didSupply {
                outStatus.pointee = .noDataNow
                return nil
            }
            didSupply = true
            outStatus.pointee = .haveData
            return buffer
        }

        guard status != .error, error == nil, let chPtr = outBuffer.int16ChannelData else {
            return []
        }
        let count = Int(outBuffer.frameLength)
        return Array(UnsafeBufferPointer(start: chPtr[0], count: count))
    }

    private static func extractFloatChannelAsInt16(buffer: AVAudioPCMBuffer) -> [Int16] {
        guard let chPtr = buffer.floatChannelData else { return [] }
        let count = Int(buffer.frameLength)
        var out = [Int16]()
        out.reserveCapacity(count)
        for i in 0..<count {
            let scaled = max(-1.0, min(1.0, chPtr[0][i])) * 32767.0
            out.append(Int16(scaled))
        }
        return out
    }
}

struct SleepAudioView: View {
    @Environment(\.presentationMode) var presentationMode
    @ObservedObject var repository: DataRepository
    var onAnalysisComplete: (String) -> Void

    @StateObject private var controller = SleepAudioRecorderController()

    var body: some View {
        VStack(spacing: 24) {
            HStack {
                Button(action: {
                    controller.cancel()
                    self.presentationMode.wrappedValue.dismiss()
                }) {
                    Image(systemName: "chevron.left").foregroundColor(.white)
                    Text("이전").foregroundColor(.white)
                }
                Spacer()
                Text("수면 숨소리/코골이 분석").bold().foregroundColor(.white)
                Spacer()
            }
            .padding()

            Text(
                controller.isRecording
                    ? "수면 호흡 음향 수집 중... (\(controller.remainingSeconds)초 남음)"
                    : controller.isAnalyzing
                        ? "스펙트럼 분석 중..."
                        : "기기를 침대 협탁에 두고 15초간 분석을 시작해 보세요"
            )
            .foregroundColor(.white)
            .font(.headline)
            .multilineTextAlignment(.center)
            .padding()

            if let err = controller.errorMessage {
                Text(err)
                    .font(.caption)
                    .foregroundColor(.red)
                    .multilineTextAlignment(.center)
                    .padding(.horizontal)
            }

            // Real RMS amplitude bar visualizer
            ZStack {
                RoundedRectangle(cornerRadius: 16)
                    .fill(Color(red: 0.12, green: 0.16, blue: 0.23))
                    .frame(height: 200)

                HStack(spacing: 6) {
                    ForEach(Array(controller.levelBars.enumerated()), id: \.offset) { _, height in
                        RoundedRectangle(cornerRadius: 3)
                            .fill(Color(red: 0.75, green: 0.52, blue: 0.99))
                            .frame(width: 6, height: controller.isRecording ? height : 10)
                            .animation(.easeOut(duration: 0.1), value: height)
                    }
                }
            }
            .padding()

            if controller.isRecording {
                Text("실시간 음량: \(String(format: "%.1f", controller.decibel)) dB")
                    .bold()
                    .font(.title2)
                    .foregroundColor(Color(red: 0.75, green: 0.52, blue: 0.99))
            }

            Spacer()

            if controller.isRecording {
                Button(action: {
                    controller.stopAndAnalyze()
                }) {
                    Text(controller.elapsedSeconds >= 1 ? "중단하고 분석하기" : "진단 음향 채집 중...")
                        .bold()
                        .padding()
                        .frame(maxWidth: .infinity)
                        .background(Color(red: 0.75, green: 0.52, blue: 0.99).opacity(0.85))
                        .foregroundColor(.white)
                        .cornerRadius(12)
                }
                .padding()
                .disabled(controller.elapsedSeconds < 1)
            } else {
                Button(action: {
                    controller.start { result in
                        repository.saveResult(result)
                        self.presentationMode.wrappedValue.dismiss()
                        onAnalysisComplete(result.id)
                    }
                }) {
                    Text(controller.permissionDenied ? "권한 재요청" : "15초 수면 호흡 검사 시작")
                        .bold()
                        .padding()
                        .frame(maxWidth: .infinity)
                        .background(Color(red: 0.75, green: 0.52, blue: 0.99))
                        .foregroundColor(.white)
                        .cornerRadius(12)
                }
                .padding()
                .disabled(controller.isAnalyzing)
            }
        }
        .background(Color(red: 0.06, green: 0.09, blue: 0.16).edgesIgnoringSafeArea(.all))
        .navigationBarHidden(true)
        .onDisappear {
            controller.cancel()
        }
    }
}
