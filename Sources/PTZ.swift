import Foundation
import Network

/// Gira a camera pela rede da casa (ONVIF, porta 5000). Cada comando anda um passo.
enum PTZ {
    enum Direction {
        case up, down, left, right
        /// Codigo do mesmo comando na nuvem.
        var nuvem: UInt8 {
            switch self {
            case .left: return 0
            case .right: return 1
            case .up: return 2
            case .down: return 3
            }
        }
        var vector: (x: Int, y: Int) {
            switch self {
            case .up: return (0, 1)
            case .down: return (0, -1)
            case .left: return (-1, 0)
            case .right: return (1, 0)
            }
        }
    }

    /// A camera as vezes derruba a conexao quando esta ocupada com o video: tenta de novo.
    static func move(host: String, _ direction: Direction) async -> Bool {
        for attempt in 0..<4 {
            if attempt > 0 { try? await Task.sleep(nanoseconds: 400_000_000) }
            if await send(host: host, direction) { return true }
        }
        return false
    }

    private static func send(host: String, _ direction: Direction) async -> Bool {
        let v = direction.vector
        // o Timeout e obrigatorio: sem ele a Porta da Rua aceita o comando, mas nao gira
        let body = """
        <?xml version="1.0" encoding="UTF-8"?>
        <s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope" xmlns:tptz="http://www.onvif.org/ver20/ptz/wsdl" xmlns:tt="http://www.onvif.org/ver10/schema"><s:Body><tptz:ContinuousMove><tptz:ProfileToken>IPCProfilesToken0</tptz:ProfileToken><tptz:Velocity><tt:PanTilt x="\(v.x)" y="\(v.y)"/></tptz:Velocity><tptz:Timeout>PT1S</tptz:Timeout></tptz:ContinuousMove></s:Body></s:Envelope>
        """
        let head = [
            "POST /onvif/ptz_service HTTP/1.1",
            "Host: \(host):5000",
            "Content-Type: application/soap+xml; charset=utf-8",
            "Content-Length: \(body.utf8.count)",
            "Connection: close"
        ].joined(separator: "\r\n") + "\r\n\r\n"
        return await Exchange(host: host, text: head + body).run()
    }

    /// Uma ida e volta: manda o pedido e espera a confirmacao da camera.
    private final class Exchange {
        private let connection: NWConnection
        private let text: String
        private let queue = DispatchQueue(label: "ptz")
        private var answer = ""
        private var continuation: CheckedContinuation<Bool, Never>?

        init(host: String, text: String) {
            self.text = text
            connection = NWConnection(host: NWEndpoint.Host(host), port: 5000, using: .tcp)
        }

        func run() async -> Bool {
            await withCheckedContinuation { continuation in
                queue.async {
                    self.continuation = continuation
                    self.connection.stateUpdateHandler = { state in
                        switch state {
                        case .ready:
                            self.connection.send(content: Data(self.text.utf8), completion: .contentProcessed { error in
                                if error != nil { self.finish(false) }
                            })
                            self.read()
                        case .failed: self.finish(false)
                        default: break
                        }
                    }
                    self.connection.start(queue: self.queue)
                    self.queue.asyncAfter(deadline: .now() + 4) { self.finish(false) }
                }
            }
        }

        private func read() {
            connection.receive(minimumIncompleteLength: 1, maximumLength: 16384) { data, _, complete, error in
                if let data { self.answer += String(decoding: data, as: UTF8.self) }
                if self.answer.contains("ContinuousMoveResponse") {
                    self.finish(true)
                } else if complete || error != nil {
                    self.finish(false)
                } else if self.continuation != nil {
                    self.read()
                }
            }
        }

        private func finish(_ ok: Bool) {
            guard let continuation else { return }
            self.continuation = nil
            connection.stateUpdateHandler = nil
            connection.cancel()
            continuation.resume(returning: ok)
        }
    }
}
