import SwiftUI
import AVFoundation

final class VoiceRecorderController: ObservableObject {
    @Published var isRecording = false
    @Published var isAnalyzing = false
    @Published var remainingSeconds = 4
    @Published var voicePulseScale: CGFloat = 1.0
    @Published var currentLevelDb: Float = 20.0
    @Published var permissionDenied = false
    @Published var errorMessage: String?

    private let targetSampleRate: Double = 16000.0
    private let durationSec = 4

    private let audioEngine = AVAudioEngine()
    private let bufferQueue = DispatchQueue(label: "com.nailnutri.voice.audio")
    private var samples: [Int16] = []
    private var actualSampleRate: Int = 16000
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
            self?.voicePulseScale = 1.0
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
                let normalized = CGFloat(max(0.0, min(1.0, (db - 30.0) / 50.0)))

                DispatchQueue.main.async { [weak self] in
                    guard let self = self, self.isRecording else { return }
                    self.currentLevelDb = db
                    self.voicePulseScale = 1.0 + normalized * 0.55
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

        remainingSeconds = durationSec
        isRecording = true

        var elapsed = 0
        timer?.invalidate()
        timer = Timer.scheduledTimer(withTimeInterval: 1.0, repeats: true) { [weak self] _ in
            guard let self = self, self.isRecording else { return }
            elapsed += 1
            self.remainingSeconds = max(0, self.durationSec - elapsed)
            if self.remainingSeconds <= 0 {
                self.stopAndAnalyze()
            }
        }
    }

    private func stopAndAnalyze() {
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
            self?.voicePulseScale = 1.0
        }

        let snapshot: ([Int16], Int) = bufferQueue.sync {
            (self.samples, self.actualSampleRate)
        }
        let callback = self.onComplete

        DispatchQueue.global(qos: .userInitiated).async {
            let result = VoiceAnalyzer.analyzeVoice(
                audioSamples: snapshot.0,
                imagePath: "ios_voice.wav",
                sampleRate: snapshot.1
            )
            DispatchQueue.main.async { [weak self] in
                self?.isAnalyzing = false
                callback?(result)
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

struct VoiceAnalysisView: View {
    @Environment(\.presentationMode) var presentationMode
    @ObservedObject var repository: DataRepository
    var onAnalysisComplete: (String) -> Void

    @StateObject private var controller = VoiceRecorderController()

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
                Text("4초 발성 신경 피로도 분석").bold().foregroundColor(.white)
                Spacer()
            }
            .padding()

            Text("아-- 소리를 4초간 일정하게 내주세요")
                .foregroundColor(.white)
                .font(.headline)

            if let err = controller.errorMessage {
                Text(err)
                    .font(.caption)
                    .foregroundColor(.red)
                    .multilineTextAlignment(.center)
                    .padding(.horizontal)
            }

            Spacer()

            // Live RMS-driven microphone pulse circle
            ZStack {
                Circle()
                    .fill(Color(red: 0.98, green: 0.75, blue: 0.14).opacity(controller.isRecording ? 0.18 : 0.08))
                    .frame(width: 150 * controller.voicePulseScale, height: 150 * controller.voicePulseScale)

                Circle()
                    .fill(Color(red: 0.98, green: 0.75, blue: 0.14))
                    .frame(width: 100, height: 100)
                    .overlay(
                        Text(controller.isRecording ? "\(controller.remainingSeconds)초" : (controller.isAnalyzing ? "분석" : "준비"))
                            .font(.title).bold()
                            .foregroundColor(.white)
                    )
            }
            .animation(.easeOut(duration: 0.12), value: controller.voicePulseScale)

            if controller.isRecording {
                Text("입력 음량: \(String(format: "%.1f", controller.currentLevelDb)) dB")
                    .font(.subheadline)
                    .foregroundColor(.white.opacity(0.8))
            }

            Spacer()

            Button(action: {
                controller.start { result in
                    repository.saveResult(result)
                    self.presentationMode.wrappedValue.dismiss()
                    onAnalysisComplete(result.id)
                }
            }) {
                Text(
                    controller.isRecording
                        ? "성대 마이크 신호 채집 중..."
                        : controller.isAnalyzing
                            ? "발성 피로도 분석 중..."
                            : controller.permissionDenied
                                ? "권한 재요청"
                                : "목소리 분석 시작"
                )
                .bold()
                .padding()
                .frame(maxWidth: .infinity)
                .background(Color(red: 0.98, green: 0.75, blue: 0.14))
                .foregroundColor(.black)
                .cornerRadius(12)
            }
            .padding()
            .disabled(controller.isRecording || controller.isAnalyzing)
        }
        .background(Color(red: 0.06, green: 0.09, blue: 0.16).edgesIgnoringSafeArea(.all))
        .navigationBarHidden(true)
        .onDisappear {
            controller.cancel()
        }
    }
}
