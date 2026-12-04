import Foundation
import Network
import ComposeApp

/// Pure Network.framework (`NWBrowser` + TLS `NWConnection`) bridge backing `CastPlatform.ios.kt`.
enum NuvioCastBridge {
    private static var registered = false

    static func registerIfNeeded() {
        guard !registered else { return }
        registered = true
        NuvioIosCastBridge.shared.register(
            startDiscovery: { onDeviceFound in
                let params = NWParameters.tcp
                params.includePeerToPeer = true
                let browser = NWBrowser(for: .bonjour(type: "_googlecast._tcp", domain: "local."), using: params)
                let queue = DispatchQueue(label: "com.nuvio.cast.discovery")
                var activeConnections: [NWConnection] = []

                browser.browseResultsChangedHandler = { results, _ in
                    for result in results {
                        guard case let .service(name, type, domain, _) = result.endpoint else { continue }
                        let conn = NWConnection(to: .service(name: name, type: type, domain: domain, interface: nil), using: .tcp)
                        activeConnections.append(conn)
                        conn.stateUpdateHandler = { state in
                            if case .ready = state {
                                if let endpoint = conn.currentPath?.remoteEndpoint,
                                   case let .hostPort(host, port) = endpoint {
                                    let hostStr = "\(host)".components(separatedBy: "%").first ?? "\(host)"
                                    onDeviceFound("cast:\(name)", name, hostStr, KotlinInt(integerLiteral: Int(port.rawValue)), nil)
                                }
                                conn.cancel()
                            }
                        }
                        conn.start(queue: queue)
                    }
                }
                browser.start(queue: queue)

                return {
                    browser.cancel()
                    activeConnections.forEach { $0.cancel() }
                    activeConnections.removeAll()
                }
            },
            openTls: { host, port, _, onConnected, onError in
                let tlsOptions = NWProtocolTLS.Options()
                sec_protocol_options_set_verify_block(
                    tlsOptions.securityProtocolOptions,
                    { _, _, verifyComplete in
                        // Chromecast LAN port 8009 uses self-signed certificates.
                        verifyComplete(true)
                    },
                    DispatchQueue.global(qos: .userInitiated)
                )
                let params = NWParameters(tls: tlsOptions, tcp: NWProtocolTCP.Options())
                let nwPort = NWEndpoint.Port(integerLiteral: UInt16(clamping: port.intValue))
                let conn = NWConnection(host: NWEndpoint.Host(host), port: nwPort, using: params)
                let queue = DispatchQueue(label: "com.nuvio.cast.tls.\(host)")

                var frameHandler: ((String) -> Void)?
                var closeHandler: ((String?) -> Void)?
                var didConnect = false

                func readNextFrame() {
                    conn.receive(minimumIncompleteLength: 4, maximumLength: 4) { headerData, _, isComplete, error in
                        if let error = error {
                            closeHandler?(error.localizedDescription)
                            conn.cancel()
                            return
                        }
                        guard let header = headerData, header.count == 4 else {
                            if isComplete { closeHandler?("Cast receiver closed connection") }
                            conn.cancel()
                            return
                        }
                        let len = (Int(header[0]) << 24) | (Int(header[1]) << 16) | (Int(header[2]) << 8) | Int(header[3])
                        guard len > 0 && len <= 2 * 1024 * 1024 else {
                            closeHandler?("Invalid Cast frame size")
                            conn.cancel()
                            return
                        }
                        conn.receive(minimumIncompleteLength: len, maximumLength: len) { bodyData, _, _, bodyErr in
                            if let bodyErr = bodyErr {
                                closeHandler?(bodyErr.localizedDescription)
                                conn.cancel()
                                return
                            }
                            if let body = bodyData, body.count == len {
                                frameHandler?(body.base64EncodedString())
                                readNextFrame()
                            } else {
                                closeHandler?("Truncated Cast frame")
                                conn.cancel()
                            }
                        }
                    }
                }

                conn.stateUpdateHandler = { state in
                    switch state {
                    case .ready:
                        if !didConnect {
                            didConnect = true
                            readNextFrame()
                            onConnected(
                                { b64 in
                                    guard let body = Data(base64Encoded: b64) else { return }
                                    var len = UInt32(body.count).bigEndian
                                    var framed = Data(bytes: &len, count: 4)
                                    framed.append(body)
                                    conn.send(content: framed, completion: .contentProcessed { _ in })
                                },
                                {
                                    conn.cancel()
                                },
                                { onFrame, onClosed in
                                    frameHandler = onFrame
                                    closeHandler = onClosed
                                }
                            )
                        }
                    case let .failed(error):
                        if !didConnect {
                            onError(error.localizedDescription)
                        } else {
                            closeHandler?(error.localizedDescription)
                        }
                    case .cancelled:
                        if didConnect {
                            closeHandler?("Connection cancelled")
                        }
                    default:
                        break
                    }
                }
                conn.start(queue: queue)
            }
        )
    }
}
