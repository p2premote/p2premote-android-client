import Foundation
import Darwin

final class TunnelControl {
    private var descriptor: Int32 = -1
    init(host: String, port: UInt16, sourceID: Int64) throws {
        descriptor = Darwin.socket(AF_INET, SOCK_STREAM, 0)
        guard descriptor >= 0 else { throw MobileError(message: "无法创建健康连接") }
        do {
            var address = sockaddr_in()
            address.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
            address.sin_family = sa_family_t(AF_INET)
            address.sin_port = port.bigEndian
            guard inet_pton(AF_INET, host, &address.sin_addr) == 1 else { throw MobileError(message: "虚拟 IP 无效") }
            let flags = fcntl(descriptor, F_GETFL)
            _ = fcntl(descriptor, F_SETFL, flags | O_NONBLOCK)
            let connected = withUnsafePointer(to: &address) {
                $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { Darwin.connect(descriptor, $0, socklen_t(MemoryLayout<sockaddr_in>.size)) }
            }
            if connected != 0 {
                guard errno == EINPROGRESS else { throw MobileError(message: "健康连接失败") }
                var event = pollfd(fd: descriptor, events: Int16(POLLOUT), revents: 0)
                guard poll(&event, 1, 3000) > 0 else { throw MobileError(message: "健康连接超时") }
                var code: Int32 = 0
                var size = socklen_t(MemoryLayout<Int32>.size)
                guard getsockopt(descriptor, SOL_SOCKET, SO_ERROR, &code, &size) == 0, code == 0 else { throw MobileError(message: "健康连接失败") }
            }
            _ = fcntl(descriptor, F_SETFL, flags)
            var timeout = timeval(tv_sec: 5, tv_usec: 0)
            var one: Int32 = 1
            setsockopt(descriptor, SOL_SOCKET, SO_RCVTIMEO, &timeout, socklen_t(MemoryLayout<timeval>.size))
            setsockopt(descriptor, SOL_SOCKET, SO_SNDTIMEO, &timeout, socklen_t(MemoryLayout<timeval>.size))
            setsockopt(descriptor, SOL_SOCKET, SO_NOSIGPIPE, &one, socklen_t(MemoryLayout<Int32>.size))
            try write(["t": "Hello", "c": ["source_device_id": sourceID, "protocol_version": 3]])
            let ack = try read()
            let data = ack["c"] as? [String: Any] ?? [:]
            let version = data["protocol_version"] as? Int ?? 0
            guard ack["t"] as? String == "HelloAck", data["ok"] as? Bool == true, version == 0 || version >= 3 else {
                throw MobileError(message: "对端拒绝健康通道握手，请检查两端版本")
            }
        } catch { Darwin.close(descriptor); descriptor = -1; throw error }
    }
    deinit { if descriptor >= 0 { Darwin.close(descriptor) } }
    static func encode(_ value: [String: Any]) throws -> Data {
        let payload = try JSONSerialization.data(withJSONObject: value)
        guard payload.count <= 65536 else { throw MobileError(message: "控制消息过大") }
        let bytes = payload.count <= 63 ? 1 : payload.count <= 16383 ? 2 : 3
        let header = (payload.count << 2) | (bytes - 1)
        var frame = Data((0..<bytes).map { UInt8((header >> ($0 * 8)) & 255) })
        frame.append(payload)
        return frame
    }
    func write(_ value: [String: Any]) throws {
        let frame = try Self.encode(value)
        try frame.withUnsafeBytes { raw in
            var offset = 0
            while offset < raw.count {
                let count = Darwin.send(descriptor, raw.baseAddress!.advanced(by: offset), raw.count - offset, 0)
                if count < 0 && errno == EINTR { continue }
                guard count > 0 else { throw MobileError(message: "控制消息发送失败") }
                offset += count
            }
        }
    }
    private func bytes(_ length: Int) throws -> Data {
        var value = Data(count: length)
        try value.withUnsafeMutableBytes { raw in
            var offset = 0
            while offset < length {
                let count = Darwin.recv(descriptor, raw.baseAddress!.advanced(by: offset), length - offset, 0)
                if count < 0 && errno == EINTR { continue }
                guard count > 0 else { throw MobileError(message: count == 0 ? "对端已断开连接" : "健康通道响应超时") }
                offset += count
            }
        }
        return value
    }
    func read() throws -> [String: Any] {
        let first = Int(try bytes(1)[0])
        let extra = first & 3
        var header = first
        for index in 0..<extra { header |= Int(try bytes(1)[0]) << ((index + 1) * 8) }
        let length = header >> 2
        guard length <= 65536 else { throw MobileError(message: "控制消息长度无效") }
        guard let value = try JSONSerialization.jsonObject(with: bytes(length)) as? [String: Any] else {
            throw MobileError(message: "控制消息格式无效")
        }
        return value
    }
    func stopPeer() throws {
        try write(["t": "Stop", "c": ["reason": "remote_manual_disconnect"]])
        Darwin.shutdown(descriptor, SHUT_WR)
        var byte: UInt8 = 0
        while true {
            let count = Darwin.recv(descriptor, &byte, 1, 0)
            if count == 0 { return }
            if count < 0 && errno == EINTR { continue }
            if count < 0 { throw MobileError(message: "等待对端关闭连接超时") }
        }
    }
}
