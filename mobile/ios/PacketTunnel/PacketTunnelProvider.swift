import Foundation
import NetworkExtension
import Darwin

#if targetEnvironment(simulator)
final class PacketTunnelProvider: NEPacketTunnelProvider {
    override func startTunnel(options: [String: NSObject]?, completionHandler: @escaping (Error?) -> Void) {
        completionHandler(MobileError(message: "iOS 模拟器不支持 VPN 隧道"))
    }
}
#else
private struct PeerStopped: LocalizedError {
    var errorDescription: String? { "对端已断开连接" }
}

final class PacketTunnelProvider: NEPacketTunnelProvider {
    private let stateLock = NSLock()
    private let nativeQueue = DispatchQueue(label: "top.p2premote.ios.native")
    private let api = MobileAPI()
    private var generation = 0
    private var snapshot: [String: Any] = ["state": "idle"]
    private var target: [String: Any] = [:]
    private var peer: [String: Any] = [:]
    private var sourceID: Int64 = 0
    private var job: Task<Void, Never>?

    private func current(_ expected: Int) -> Bool {
        stateLock.lock(); defer { stateLock.unlock() }
        return generation == expected
    }
    private func update(_ value: [String: Any], generation expected: Int) {
        stateLock.lock(); defer { stateLock.unlock() }
        guard generation == expected else { return }
        value.forEach { snapshot[$0.key] = $0.value }
        if let message = value["message"] as? String {
            MobileDiagnostics.append(message)
        }
    }
    override func startTunnel(options: [String: NSObject]?, completionHandler: @escaping (Error?) -> Void) {
        stateLock.lock(); generation += 1; let expected = generation; stateLock.unlock()
        target = (protocolConfiguration as? NETunnelProviderProtocol)?.providerConfiguration ?? [:]
        job = Task {
          var initialCompleted = false
          var initialAttempt = 0
          let initialMaxAttempts = 5
          let initialBackoffs = [3, 5, 8, 12]
          var recoveryAttempt = 0
          let recoveryMaxAttempts = 4
          while current(expected) && !Task.isCancelled {
            let attemptNumber = initialCompleted ? (recoveryAttempt + 1) : (initialAttempt + 1)
            let maxAttempts = initialCompleted ? recoveryMaxAttempts : initialMaxAttempts
            let suffix = attemptNumber > 1 ? "（第 \(attemptNumber)/\(maxAttempts) 次尝试）" : ""
            var opened: [String: Any] = [:]
            var reported = false
            do {
                let session = try await api.session()
                sourceID = session.deviceID
                let clientJob = UUID().uuidString.lowercased()
                opened = try await api.authed("/api/v1/p2p/open", method: "POST", body: [
                    "client_job_id": clientJob, "source_device_id": session.deviceID,
                    "source_device_uuid": session.deviceUUID, "target_device_id": target["peer_device_id"] ?? 0,
                    "target_device_uuid": target["peer_device_uuid"] ?? ""
                ]) as? [String: Any] ?? [:]
                guard current(expected) else { throw CancellationError() }
                let keypair = try nativeJSON(p2p_wg_keypair(), free: p2p_wg_free)
                var request = target
                request["server"] = session.server; request["access_token"] = session.accessToken
                request["device_id"] = session.deviceID; request["device_uuid"] = session.deviceUUID
                request["public_key"] = keypair["public_key"]; request["client_job_id"] = clientJob
                request["attempt"] = attemptNumber; request["max_attempts"] = maxAttempts
                for key in ["connection_id", "access_grant", "source_user_id", "source_username", "source_email"] { request[key] = opened[key] }
                update(["state": "punching", "message": "正在交换密钥并建立 P2P 通道\(suffix)"], generation: expected)
                let raw = String(data: try JSONSerialization.data(withJSONObject: request), encoding: .utf8)!
                let result: [String: Any] = try await withCheckedThrowingContinuation { continuation in
                    nativeQueue.async {
                        guard self.current(expected) else { continuation.resume(throwing: CancellationError()); return }
                        do { continuation.resume(returning: try raw.withCString { try self.nativeJSON(p2p_mobile_start($0), free: p2p_mobile_free) }) }
                        catch { continuation.resume(throwing: error) }
                    }
                }
                guard current(expected) else { throw CancellationError() }
                peer = result
                let ip = result["virtual_ip"] as? String ?? ""
                let peerIP = result["peer_virtual_ip"] as? String ?? ""
                let networks = result["exposed_lan_cidrs"] as? [String] ?? []
                let settings = NEPacketTunnelNetworkSettings(tunnelRemoteAddress: peerIP)
                settings.mtu = 1280
                let ipv4 = NEIPv4Settings(addresses: [ip], subnetMasks: ["255.255.255.255"])
                ipv4.includedRoutes = try ([peerIP + "/32"] + networks).map(Self.route)
                settings.ipv4Settings = ipv4
                try await setTunnelNetworkSettings(settings)
                guard current(expected) else { throw CancellationError() }
                let publicBytes = Data(base64Encoded: result["peer_public_key"] as? String ?? "") ?? Data()
                guard publicBytes.count == 32 else { throw MobileError(message: "对端 WireGuard 公钥无效") }
                let hex = publicBytes.map { String(format: "%02x", $0) }.joined()
                let allowed = ([peerIP + "/32"] + networks).map { "allowed_ip=\($0)\n" }.joined()
                let config = "private_key=\(keypair["private_key"] ?? "")\nlisten_port=51820\nreplace_peers=true\npublic_key=\(hex)\nendpoint=127.0.0.1:\(result["local_forward_port"] ?? 0)\nreplace_allowed_ips=true\n\(allowed)persistent_keepalive_interval=25\n"
                let error = config.withCString { c in p2p_wg_start(UnsafeMutablePointer(mutating: c), { context, packet, length in
                    guard let packet = packet, length > 0 else { return }
                    let provider = Unmanaged<PacketTunnelProvider>.fromOpaque(UnsafeRawPointer(bitPattern: context)!).takeUnretainedValue()
                    provider.packetFlow.writePackets([Data(bytes: packet, count: Int(length))], withProtocols: [NSNumber(value: AF_INET)])
                }, UInt(bitPattern: Unmanaged.passUnretained(self).toOpaque())) }
                if let error = error { defer { p2p_wg_free(error) }; throw MobileError(message: String(cString: error)) }
                readPackets(expected)
                update(["state": "handshaking", "message": "正在等待 WireGuard 握手\(suffix)"], generation: expected)
                // 对齐桌面端与 Android：WireGuard 握手等待 30 秒（60 × 500ms）
                var ready = false
                for _ in 0..<60 {
                    guard current(expected) else { throw CancellationError() }
                    if counters()["last_handshake_time_sec", default: 0] > 0 { ready = true; break }
                    try await Task.sleep(nanoseconds: 500_000_000)
                }
                guard ready else { throw MobileError(message: "WireGuard 握手超时") }
                if result["approval_required"] as? Bool == true {
                    update(["state": "waiting_approval", "message": "等待对端批准连接"], generation: expected)
                    _ = try await background { try self.nativeJSON(p2p_mobile_wait_approval(), free: p2p_mobile_free) }
                }
                let control: TunnelControl = try await background {
                    try TunnelControl(host: peerIP, port: UInt16(result["health_port"] as? Int ?? 48082), sourceID: session.deviceID)
                }
                guard current(expected) else { throw CancellationError() }
                update(["state": "connected", "message": "已连接", "virtual_ip": ip, "peer_virtual_ip": peerIP,
                    "network": result["network"] ?? "udp4", "exposed_lan": networks.joined(separator: ","),
                    "connected_at": Int(Date().timeIntervalSince1970 * 1000)], generation: expected)
                reasserting = false
                recoveryAttempt = 0
                if !initialCompleted { initialCompleted = true; completionHandler(nil) }
                reported = true
                try? await report(opened: opened, success: true, message: "")
                try await heartbeat(control, generation: expected)
                return
            } catch {
                p2p_mobile_stop(); p2p_wg_stop()
                if !reported && !opened.isEmpty { try? await report(opened: opened, success: false, message: error.localizedDescription) }
                guard current(expected), !Task.isCancelled else {
                    if !initialCompleted { completionHandler(CancellationError()) }
                    return
                }
                if !initialCompleted && Self.shouldRetryInitialAttempt(error) && initialAttempt + 1 < initialMaxAttempts {
                    let delay = initialBackoffs[min(initialAttempt, initialBackoffs.count - 1)]
                    initialAttempt += 1
                    update(["state": "preparing", "message": "第 \(initialAttempt)/\(initialMaxAttempts) 次连接失败，\(delay) 秒后重试…"], generation: expected)
                    try? await Task.sleep(nanoseconds: UInt64(delay) * 1_000_000_000)
                    if current(expected) && !Task.isCancelled { continue }
                    if !initialCompleted { completionHandler(CancellationError()) }
                    return
                }
                if initialCompleted && !(error is PeerStopped) && recoveryAttempt < recoveryMaxAttempts {
                    reasserting = true
                    let delay = [3, 6, 12, 12][min(recoveryAttempt, 3)]
                    recoveryAttempt += 1
                    update(["state": "degraded", "message": "连接中断，\(delay) 秒后自动恢复"], generation: expected)
                    try? await Task.sleep(nanoseconds: UInt64(delay) * 1_000_000_000)
                    if current(expected) && !Task.isCancelled { continue }
                    return
                }
                update(["state": "failed", "message": error.localizedDescription], generation: expected)
                if initialCompleted { cancelTunnelWithError(error) }
                else { completionHandler(error) }
                return
            }
          }
          if !initialCompleted { completionHandler(CancellationError()) }
        }
    }
    private static func shouldRetryInitialAttempt(_ error: Error) -> Bool {
        if error is CancellationError || error is PeerStopped { return false }
        let msg = error.localizedDescription
        let terminalMarkers = ["未登录", "已取消", "拒绝", "审批", "不在线", "权限", "上限", "升级", "不一致"]
        return !terminalMarkers.contains { msg.contains($0) }
    }
    private func nativeJSON(_ pointer: UnsafeMutablePointer<CChar>?, free: (UnsafeMutablePointer<CChar>?) -> Void) throws -> [String: Any] {
        guard let pointer = pointer else { throw MobileError(message: "原生模块未返回结果") }
        defer { free(pointer) }
        let data = Data(String(cString: pointer).utf8)
        let value = try JSONSerialization.jsonObject(with: data) as? [String: Any] ?? [:]
        if value["ok"] as? Bool == false || value["error"] != nil {
            throw MobileError(message: value["message"] as? String ?? value["error"] as? String ?? "连接失败")
        }
        return value
    }
    private func readPackets(_ expected: Int) {
        guard current(expected) else { return }
        packetFlow.readPackets { [weak self] packets, _ in
            guard let self = self, self.current(expected) else { return }
            for packet in packets { packet.withUnsafeBytes { _ = p2p_wg_inject(UnsafeMutableRawPointer(mutating: $0.baseAddress), Int32($0.count)) } }
            self.readPackets(expected)
        }
    }
    private func counters() -> [String: Int64] {
        guard let pointer = p2p_wg_status() else { return [:] }
        defer { p2p_wg_free(pointer) }
        var value: [String: Int64] = [:]
        for line in String(cString: pointer).split(separator: "\n") {
            let parts = line.split(separator: "=", maxSplits: 1)
            if parts.count == 2 { value[String(parts[0])] = Int64(parts[1]) ?? 0 }
        }
        return value
    }
    private func heartbeat(_ control: TunnelControl, generation expected: Int) async throws {
        while current(expected) {
            let timestamp = Int64(Date().timeIntervalSince1970 * 1000)
            let started = DispatchTime.now().uptimeNanoseconds
            try await background {
                try control.write(["t": "Ping", "c": ["ts": timestamp]])
                while true {
                    let message = try control.read()
                    if message["t"] as? String == "Stop" { throw PeerStopped() }
                    let content = message["c"] as? [String: Any] ?? [:]
                    if message["t"] as? String == "SpeedTestRequest" {
                        try control.write(["t": "SpeedTestError", "c": ["request_id": content["request_id"] ?? 0, "message": "请在手机端发起测速"]])
                        continue
                    }
                    guard message["t"] as? String == "Pong", (content["ts"] as? NSNumber)?.int64Value == timestamp else {
                        throw MobileError(message: "健康响应无效")
                    }
                    break
                }
            }
            let stats = counters()
            update(["latency_ms": (DispatchTime.now().uptimeNanoseconds - started) / 1_000_000,
                "rx_bytes": stats["rx_bytes"] ?? 0, "tx_bytes": stats["tx_bytes"] ?? 0], generation: expected)
            try await Task.sleep(nanoseconds: 5_000_000_000)
        }
    }
    override func stopTunnel(with reason: NEProviderStopReason, completionHandler: @escaping () -> Void) {
        stateLock.lock(); generation += 1; stateLock.unlock()
        job?.cancel()
        let peerIP = peer["peer_virtual_ip"] as? String
        let port = UInt16(peer["health_port"] as? Int ?? 48082)
        let source = sourceID
        DispatchQueue.global().async {
            if let peerIP = peerIP { try? TunnelControl(host: peerIP, port: port, sourceID: source).stopPeer() }
            p2p_mobile_stop()
            self.nativeQueue.async {
                p2p_wg_stop()
                completionHandler()
            }
        }
    }
    override func handleAppMessage(_ messageData: Data, completionHandler: ((Data?) -> Void)?) {
        guard let request = try? JSONSerialization.jsonObject(with: messageData) as? [String: Any] else { completionHandler?(nil); return }
        if request["command"] as? String == "speed" {
            let ip = peer["peer_virtual_ip"] as? String ?? ""
            let port = UInt16(peer["health_port"] as? Int ?? 48082)
            let source = sourceID
            DispatchQueue.global().async {
                let value: [String: Any]
                do {
                    let control = try TunnelControl(host: ip, port: port, sourceID: source)
                    var results: [Double] = []
                    for reverse in [false, true] {
                        try control.write(["t": "SpeedStart"])
                        guard try control.read()["t"] as? String == "SpeedReady" else { throw MobileError(message: "对端尚未准备测速") }
                        let raw = String(data: try JSONSerialization.data(withJSONObject: ["host": ip, "reverse": reverse]), encoding: .utf8)!
                        let result = try raw.withCString { try self.nativeJSON(p2p_mobile_speed($0), free: p2p_mobile_free) }
                        results.append(result["mbps"] as? Double ?? 0)
                    }
                    value = ["speed_success": true, "speed_upload_mbps": results[0], "speed_download_mbps": results[1]]
                } catch { value = ["speed_success": false, "message": error.localizedDescription] }
                completionHandler?(try? JSONSerialization.data(withJSONObject: value))
            }
        } else {
            stateLock.lock(); let value = snapshot; stateLock.unlock()
            completionHandler?(try? JSONSerialization.data(withJSONObject: value))
        }
    }
    private func report(opened: [String: Any], success: Bool, message: String) async throws {
        _ = try await api.authed("/api/v1/p2p/end", method: "POST", body: [
            "connection_id": opened["connection_id"] ?? "", "log_id": opened["log_id"] ?? 0,
            "success": success, "client_type": "ios", "client_version": target["client_version"] ?? "",
            "source_device_id": sourceID, "target_device_id": target["peer_device_id"] ?? 0,
            "selected_network": peer["network"] ?? "", "error_message": message])
    }
    private func background<T>(_ body: @escaping () throws -> T) async throws -> T {
        try await withCheckedThrowingContinuation { continuation in
            DispatchQueue.global().async { do { continuation.resume(returning: try body()) } catch { continuation.resume(throwing: error) } }
        }
    }
    private static func route(_ cidr: String) throws -> NEIPv4Route {
        let parts = cidr.split(separator: "/")
        guard parts.count == 2, let prefix = Int(parts[1]), (0...32).contains(prefix) else { throw MobileError(message: "对端网段无效：\(cidr)") }
        let mask = prefix == 0 ? UInt32(0) : UInt32.max << (32 - prefix)
        let text = (0..<4).map { String((mask >> ((3 - $0) * 8)) & 255) }.joined(separator: ".")
        return NEIPv4Route(destinationAddress: String(parts[0]), subnetMask: text)
    }
}
#endif
