import Foundation
import Network
import CryptoKit

/// Cliente RTSP minimo (video e audio pela mesma conexao TCP), feito para as cameras Yoosee.
/// Todos os metodos e avisos rodam na fila `queue`.
final class RTSPClient {
    struct Config {
        var host: String
        var path: String
        var user: String
        var password: String
        /// Alguns firmwares recusam o DESCRIBE com senha (erro 400), mas aceitam SETUP/PLAY direto.
        var skipDescribe: Bool
        var wantAudio: Bool
    }

    struct MediaInfo {
        var hevc = false
        var audioRate: Double = 16000
        var hasAudio = false
    }

    enum Failure: Equatable {
        case wrongPassword
        case network(String)
    }

    var onReady: ((MediaInfo) -> Void)?
    var onVideoPacket: (([UInt8]) -> Void)?
    var onAudioPacket: (([UInt8]) -> Void)?
    var onFailure: ((Failure) -> Void)?

    private enum Step { case describe, describeAuth, setupVideo, setupAudio, play, playing }

    private let config: Config
    private let queue: DispatchQueue
    private var connection: NWConnection?
    private var buffer: [UInt8] = []
    private var position = 0
    private var cseq = 0
    private var step = Step.describe
    private var realm = ""
    private var nonce: String?
    private var session: String?
    private var media = MediaInfo()
    private var finished = false

    private var baseURL: String { "rtsp://\(config.host):554\(config.path)" }

    init(config: Config, queue: DispatchQueue) {
        self.config = config
        self.queue = queue
    }

    // MARK: Ligar e desligar

    func start() {
        let tcp = NWProtocolTCP.Options()
        tcp.connectionTimeout = 8
        tcp.noDelay = true
        let conn = NWConnection(host: NWEndpoint.Host(config.host), port: 554,
                                using: NWParameters(tls: nil, tcp: tcp))
        connection = conn
        conn.stateUpdateHandler = { [weak self] state in
            guard let self, !self.finished else { return }
            switch state {
            case .ready: self.begin()
            case .failed(let error): self.fail(.network(error.localizedDescription))
            default: break
            }
        }
        receive(on: conn)
        conn.start(queue: queue)
    }

    /// Avisa a camera que terminou. A Porta da Rua so aceita uma conexao por vez.
    func stop() {
        guard !finished else { return }
        finished = true
        guard let conn = connection else { return }
        connection = nil
        if session != nil {
            let text = request("TEARDOWN", url: baseURL, headers: [])
            conn.send(content: Data(text.utf8), completion: .contentProcessed { _ in conn.cancel() })
            queue.asyncAfter(deadline: .now() + 0.5) { conn.cancel() }
        } else {
            conn.cancel()
        }
    }

    private func fail(_ failure: Failure) {
        guard !finished else { return }
        stop()
        onFailure?(failure)
    }

    private func begin() {
        if config.skipDescribe {
            media = MediaInfo(hevc: false, audioRate: 16000, hasAudio: config.wantAudio)
            sendSetupVideo()
        } else {
            step = .describe
            send("DESCRIBE", url: baseURL, headers: ["Accept: application/sdp"])
        }
    }

    // MARK: Pedidos

    private func request(_ method: String, url: String, headers: [String]) -> String {
        cseq += 1
        var lines = ["\(method) \(url) RTSP/1.0", "CSeq: \(cseq)"]
        lines += headers
        if let nonce {
            let a = md5("\(config.user):\(realm):\(config.password)")
            let b = md5("\(method):\(url)")
            let response = md5("\(a):\(nonce):\(b)")
            lines.append("Authorization: Digest username=\"\(config.user)\", realm=\"\(realm)\", nonce=\"\(nonce)\", uri=\"\(url)\", response=\"\(response)\"")
        }
        if let session { lines.append("Session: \(session)") }
        return lines.joined(separator: "\r\n") + "\r\n\r\n"
    }

    private func send(_ method: String, url: String, headers: [String]) {
        let text = request(method, url: url, headers: headers)
        connection?.send(content: Data(text.utf8), completion: .contentProcessed { [weak self] error in
            if let error { self?.fail(.network(error.localizedDescription)) }
        })
    }

    private func sendSetupVideo() {
        step = .setupVideo
        send("SETUP", url: baseURL + "/track1", headers: ["Transport: RTP/AVP/TCP;unicast;interleaved=0-1"])
    }

    private func sendPlay() {
        step = .play
        // avisa antes do PLAY: a Porta da Rua comeca a mandar video antes mesmo de responder
        onReady?(media)
        send("PLAY", url: baseURL, headers: ["Range: npt=0.000-"])
    }

    private func md5(_ text: String) -> String {
        Insecure.MD5.hash(data: Data(text.utf8)).map { String(format: "%02x", $0) }.joined()
    }

    // MARK: Leitura

    private func receive(on conn: NWConnection) {
        conn.receive(minimumIncompleteLength: 1, maximumLength: 65536) { [weak self] data, _, isComplete, error in
            guard let self, !self.finished else { return }
            if let data, !data.isEmpty {
                self.buffer.append(contentsOf: data)
                self.parse()
            }
            if self.finished { return }
            if let error { self.fail(.network(error.localizedDescription)); return }
            if isComplete { self.fail(.network("a câmera encerrou a conexão")); return }
            self.receive(on: conn)
        }
    }

    private func parse() {
        while !finished, position < buffer.count {
            if buffer[position] == 0x24 { // '$' = pacote de midia
                guard buffer.count - position >= 4 else { break }
                let channel = buffer[position + 1]
                let length = Int(buffer[position + 2]) << 8 | Int(buffer[position + 3])
                guard buffer.count - position >= 4 + length else { break }
                let packet = Array(buffer[(position + 4)..<(position + 4 + length)])
                position += 4 + length
                if channel == 0 { onVideoPacket?(packet) } else if channel == 2 { onAudioPacket?(packet) }
            } else if buffer[position] == 0x52 { // 'R' = resposta "RTSP/1.0 ..."
                guard let response = takeResponse() else { break }
                handle(response)
            } else {
                position += 1
            }
        }
        // descarta o que ja foi lido
        if position == buffer.count {
            buffer.removeAll(keepingCapacity: true)
            position = 0
        } else if position > 262_144 {
            buffer.removeFirst(position)
            position = 0
        }
    }

    private func takeResponse() -> String? {
        var i = position
        let limit = buffer.count - 3
        while i < limit {
            if buffer[i] == 13, buffer[i + 1] == 10, buffer[i + 2] == 13, buffer[i + 3] == 10 {
                let head = String(decoding: buffer[position..<i], as: UTF8.self)
                let bodyStart = i + 4
                let length = header("Content-Length", in: head).flatMap { Int($0) } ?? 0
                guard length >= 0, buffer.count - bodyStart >= length else { return nil }
                let body = String(decoding: buffer[bodyStart..<(bodyStart + length)], as: UTF8.self)
                position = bodyStart + length
                return head + "\r\n\r\n" + body
            }
            i += 1
        }
        return nil
    }

    private func header(_ name: String, in text: String) -> String? {
        for line in text.components(separatedBy: "\r\n") {
            guard let colon = line.firstIndex(of: ":") else { continue }
            if line[..<colon].caseInsensitiveCompare(name) == .orderedSame {
                return line[line.index(after: colon)...].trimmingCharacters(in: .whitespaces)
            }
        }
        return nil
    }

    private func quoted(_ key: String, in text: String) -> String? {
        guard let start = text.range(of: key + "=\"") else { return nil }
        let rest = text[start.upperBound...]
        guard let end = rest.firstIndex(of: "\"") else { return nil }
        return String(rest[..<end])
    }

    private func handle(_ response: String) {
        let parts = response.prefix(64).split(separator: " ")
        let code = parts.count > 1 ? Int(parts[1].prefix(3)) ?? 0 : 0

        if code == 401 {
            guard step == .describe, nonce == nil,
                  let newRealm = quoted("realm", in: response),
                  let newNonce = quoted("nonce", in: response) else {
                fail(.wrongPassword)
                return
            }
            realm = newRealm
            nonce = newNonce
            step = .describeAuth
            send("DESCRIBE", url: baseURL, headers: ["Accept: application/sdp"])
            return
        }
        guard code == 200 else {
            fail(.network("a câmera respondeu erro \(code)"))
            return
        }

        switch step {
        case .describe, .describeAuth:
            readSDP(response)
            sendSetupVideo()
        case .setupVideo:
            if let value = header("Session", in: response) {
                session = value.components(separatedBy: ";").first
            }
            if media.hasAudio {
                step = .setupAudio
                send("SETUP", url: baseURL + "/track2", headers: ["Transport: RTP/AVP/TCP;unicast;interleaved=2-3"])
            } else {
                sendPlay()
            }
        case .setupAudio:
            sendPlay()
        case .play:
            step = .playing
        case .playing:
            break
        }
    }

    private func readSDP(_ text: String) {
        let upper = text.uppercased()
        media.hevc = upper.contains("H265/") || upper.contains("HEVC/")
        media.hasAudio = config.wantAudio && upper.contains("M=AUDIO")
        if let range = upper.range(of: "PCMA/") {
            let digits = upper[range.upperBound...].prefix { $0.isNumber }
            if let rate = Double(digits), rate >= 8000 { media.audioRate = rate }
        }
    }
}
