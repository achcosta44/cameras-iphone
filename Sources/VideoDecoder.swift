import Foundation
import CoreMedia
import CoreVideo
import VideoToolbox

/// Junta os pacotes da rede em quadros e decodifica H.264/H.265 no chip do iPhone.
/// Usar sempre na mesma fila.
final class VideoDecoder {
    var onFrame: ((CVPixelBuffer) -> Void)?

    private let hevc: Bool
    private var fragment: [UInt8] = []
    private var frame: [[UInt8]] = []
    private var timestamp: UInt32?

    private var vps: [UInt8]?
    private var sps: [UInt8]?
    private var pps: [UInt8]?
    private var format: CMVideoFormatDescription?
    private var session: VTDecompressionSession?
    private var waitingKeyframe = true

    init(hevc: Bool) { self.hevc = hevc }

    deinit { closeSession() }

    private func closeSession() {
        if let session { VTDecompressionSessionInvalidate(session) }
        session = nil
    }

    // MARK: Pacotes -> partes (NAL)

    func add(packet p: [UInt8]) {
        guard p.count > 14, p[0] >> 6 == 2 else { return }
        var start = 12 + Int(p[0] & 0x0F) * 4
        if p[0] & 0x10 != 0 { // cabecalho extra
            guard p.count > start + 4 else { return }
            start += 4 + (Int(p[start + 2]) << 8 | Int(p[start + 3])) * 4
        }
        var end = p.count
        if p[0] & 0x20 != 0 { end -= Int(p[end - 1]) }
        guard end - start > 2 else { return }

        let marker = p[1] & 0x80 != 0
        let time = UInt32(p[4]) << 24 | UInt32(p[5]) << 16 | UInt32(p[6]) << 8 | UInt32(p[7])
        if let timestamp, timestamp != time { finishFrame() }
        timestamp = time

        if hevc { splitHEVC(p, start, end) } else { splitH264(p, start, end) }
        if marker { finishFrame() }
    }

    /// Quadro completo, com as partes separadas por 00 00 01 (e assim que vem pela nuvem).
    func add(annexB d: [UInt8]) {
        var start = -1
        var i = 0
        while i + 2 < d.count {
            if d[i + 2] > 1 {
                i += 3
            } else if d[i] == 0, d[i + 1] == 0, d[i + 2] == 1 {
                if start >= 0 { add(nal: Self.trimmed(d, start, i)) }
                start = i + 3
                i += 3
            } else {
                i += 1
            }
        }
        if start >= 0 { add(nal: Self.trimmed(d, start, d.count)) }
        finishFrame()
    }

    private static func trimmed(_ d: [UInt8], _ from: Int, _ to: Int) -> [UInt8] {
        var end = to
        while end > from, d[end - 1] == 0 { end -= 1 }
        return Array(d[from..<end])
    }

    private func splitH264(_ p: [UInt8], _ start: Int, _ end: Int) {
        switch p[start] & 0x1F {
        case 28: // parte dividida em varios pacotes
            let h = p[start + 1]
            if h & 0x80 != 0 { fragment = [(p[start] & 0xE0) | (h & 0x1F)] }
            guard !fragment.isEmpty else { return }
            fragment.append(contentsOf: p[(start + 2)..<end])
            if h & 0x40 != 0 { add(nal: fragment); fragment = [] }
        case 24: // varias partes no mesmo pacote
            addAggregate(p, start + 1, end)
        default:
            add(nal: Array(p[start..<end]))
        }
    }

    private func splitHEVC(_ p: [UInt8], _ start: Int, _ end: Int) {
        switch (p[start] >> 1) & 0x3F {
        case 49:
            let h = p[start + 2]
            if h & 0x80 != 0 { fragment = [(p[start] & 0x81) | ((h & 0x3F) << 1), p[start + 1]] }
            guard !fragment.isEmpty else { return }
            fragment.append(contentsOf: p[(start + 3)..<end])
            if h & 0x40 != 0 { add(nal: fragment); fragment = [] }
        case 48:
            addAggregate(p, start + 2, end)
        default:
            add(nal: Array(p[start..<end]))
        }
    }

    private func addAggregate(_ p: [UInt8], _ from: Int, _ end: Int) {
        var i = from
        while i + 2 < end {
            let size = Int(p[i]) << 8 | Int(p[i + 1])
            i += 2
            guard size > 0, i + size <= end else { return }
            add(nal: Array(p[i..<(i + size)]))
            i += size
        }
    }

    private func add(nal: [UInt8]) {
        guard nal.count > 2 else { return }
        if hevc {
            switch (nal[0] >> 1) & 0x3F {
            case 32: update(&vps, nal)
            case 33: update(&sps, nal)
            case 34: update(&pps, nal)
            case 0...31: frame.append(nal)
            default: break
            }
        } else {
            switch nal[0] & 0x1F {
            case 7: update(&sps, nal)
            case 8: update(&pps, nal)
            case 1...5: frame.append(nal)
            default: break
            }
        }
    }

    private func update(_ stored: inout [UInt8]?, _ nal: [UInt8]) {
        if stored != nal {
            stored = nal
            format = nil // mudou a resolucao ou a configuracao
        }
    }

    private func isKeyframe(_ nal: [UInt8]) -> Bool {
        hevc ? (16...21).contains((nal[0] >> 1) & 0x3F) : nal[0] & 0x1F == 5
    }

    // MARK: Quadro completo -> imagem

    private func finishFrame() {
        guard !frame.isEmpty else { return }
        let nals = frame
        frame = []

        if format == nil {
            guard makeFormat() else { return }
            waitingKeyframe = true
        }
        if waitingKeyframe {
            guard nals.contains(where: isKeyframe) else { return }
            waitingKeyframe = false
        }
        decode(nals)
    }

    private func makeFormat() -> Bool {
        guard let sps, let pps else { return false }
        var sets = [sps, pps]
        if hevc {
            guard let vps else { return false }
            sets.insert(vps, at: 0)
        }
        let memory = sets.map { set -> UnsafeMutablePointer<UInt8> in
            let pointer = UnsafeMutablePointer<UInt8>.allocate(capacity: set.count)
            pointer.initialize(from: set, count: set.count)
            return pointer
        }
        defer { memory.forEach { $0.deallocate() } }
        let pointers = memory.map { UnsafePointer<UInt8>($0) }
        let sizes = sets.map { $0.count }

        var description: CMFormatDescription?
        let status: OSStatus
        if hevc {
            status = CMVideoFormatDescriptionCreateFromHEVCParameterSets(
                allocator: kCFAllocatorDefault, parameterSetCount: sets.count,
                parameterSetPointers: pointers, parameterSetSizes: sizes,
                nalUnitHeaderLength: 4, extensions: nil, formatDescriptionOut: &description)
        } else {
            status = CMVideoFormatDescriptionCreateFromH264ParameterSets(
                allocator: kCFAllocatorDefault, parameterSetCount: sets.count,
                parameterSetPointers: pointers, parameterSetSizes: sizes,
                nalUnitHeaderLength: 4, formatDescriptionOut: &description)
        }
        guard status == noErr, let description else { return false }

        closeSession()
        let attributes: [CFString: Any] = [
            kCVPixelBufferPixelFormatTypeKey: kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
            kCVPixelBufferIOSurfacePropertiesKey: [CFString: Any]()
        ]
        var created: VTDecompressionSession?
        guard VTDecompressionSessionCreate(
            allocator: kCFAllocatorDefault, formatDescription: description,
            decoderSpecification: nil, imageBufferAttributes: attributes as CFDictionary,
            outputCallback: nil, decompressionSessionOut: &created) == noErr,
              let created else { return false }
        format = description
        session = created
        return true
    }

    private func decode(_ nals: [[UInt8]]) {
        guard let format, let session else { return }
        var bytes: [UInt8] = []
        bytes.reserveCapacity(nals.reduce(0) { $0 + $1.count + 4 })
        for nal in nals {
            let n = UInt32(nal.count)
            bytes.append(UInt8(truncatingIfNeeded: n >> 24))
            bytes.append(UInt8(truncatingIfNeeded: n >> 16))
            bytes.append(UInt8(truncatingIfNeeded: n >> 8))
            bytes.append(UInt8(truncatingIfNeeded: n))
            bytes.append(contentsOf: nal)
        }

        var block: CMBlockBuffer?
        guard CMBlockBufferCreateWithMemoryBlock(
            allocator: kCFAllocatorDefault, memoryBlock: nil, blockLength: bytes.count,
            blockAllocator: kCFAllocatorDefault, customBlockSource: nil, offsetToData: 0,
            dataLength: bytes.count, flags: kCMBlockBufferAssureMemoryNowFlag,
            blockBufferOut: &block) == noErr, let block,
              CMBlockBufferReplaceDataBytes(with: bytes, blockBuffer: block,
                                            offsetIntoDestination: 0, dataLength: bytes.count) == noErr
        else { return }

        var timing = CMSampleTimingInfo(duration: .invalid,
                                        presentationTimeStamp: CMClockGetTime(CMClockGetHostTimeClock()),
                                        decodeTimeStamp: .invalid)
        var size = bytes.count
        var sample: CMSampleBuffer?
        guard CMSampleBufferCreateReady(
            allocator: kCFAllocatorDefault, dataBuffer: block, formatDescription: format,
            sampleCount: 1, sampleTimingEntryCount: 1, sampleTimingArray: &timing,
            sampleSizeEntryCount: 1, sampleSizeArray: &size, sampleBufferOut: &sample) == noErr,
              let sample else { return }

        var decodedImage: CVPixelBuffer?
        let status = VTDecompressionSessionDecodeFrame(session, sampleBuffer: sample, flags: [],
                                                       infoFlagsOut: nil) { status, _, image, _, _ in
            if status == noErr { decodedImage = image }
        }
        VTDecompressionSessionWaitForAsynchronousFrames(session)
        if let decodedImage {
            onFrame?(decodedImage)
        } else if status != noErr {
            // recomeca no proximo quadro completo
            closeSession()
            self.format = nil
            waitingKeyframe = true
        }
    }
}
