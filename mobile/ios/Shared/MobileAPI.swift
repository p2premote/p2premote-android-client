import Foundation
import Security

struct MobileError: LocalizedError {
    let message: String
    var errorDescription: String? { message }
}

struct MobileSession: Codable {
    var server: String
    var accessToken: String
    var refreshToken: String
    var expiresAt: Double
    var user: [String: String]
    var deviceID: Int64
    var deviceUUID: String
}

enum SessionKeychain {
    private static var query: [String: Any] {
        var query: [String: Any] = [kSecClass as String: kSecClassGenericPassword,
                                  kSecAttrService as String: "top.p2premote.mobile.session",
                                  kSecAttrAccount as String: "current"]
        #if !targetEnvironment(simulator)
        if let group = Bundle.main.object(forInfoDictionaryKey: "KeychainGroup") as? String {
            query[kSecAttrAccessGroup as String] = group
        }
        #endif
        return query
    }
    static func load() throws -> MobileSession? {
        var q = query
        q[kSecReturnData as String] = true
        q[kSecMatchLimit as String] = kSecMatchLimitOne
        var output: CFTypeRef?
        let status = SecItemCopyMatching(q as CFDictionary, &output)
        if status == errSecItemNotFound { return nil }
        guard status == errSecSuccess, let data = output as? Data else {
            throw MobileError(message: "无法读取登录状态：\(status)")
        }
        return try JSONDecoder().decode(MobileSession.self, from: data)
    }
    static func save(_ session: MobileSession) throws {
        let data = try JSONEncoder().encode(session)
        let attributes: [String: Any] = [kSecValueData as String: data,
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly]
        let status = SecItemUpdate(query as CFDictionary, attributes as CFDictionary)
        if status == errSecItemNotFound {
            var q = query
            attributes.forEach { q[$0.key] = $0.value }
            let added = SecItemAdd(q as CFDictionary, nil)
            guard added == errSecSuccess else { throw MobileError(message: "无法保存登录状态：\(added)") }
        } else if status != errSecSuccess { throw MobileError(message: "无法保存登录状态：\(status)") }
    }
    static func clear() { SecItemDelete(query as CFDictionary) }
}

actor MobileAPI {
    static let defaultServer = "https://cli.p2premote.top"
    private let transport: URLSession
    private var refreshTask: Task<MobileSession, Error>?
    init() {
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = 30
        config.timeoutIntervalForResource = 45
        transport = URLSession(configuration: config)
    }
    func request(_ server: String, _ path: String, method: String = "GET",
                 body: [String: Any]? = nil, token: String? = nil) async throws -> Any {
        guard let base = URL(string: server), base.scheme == "https", base.host != nil,
              let url = URL(string: server.trimmingCharacters(in: CharacterSet(charactersIn: "/")) + path) else {
            throw MobileError(message: "请输入有效的 HTTPS 服务器地址")
        }
        var request = URLRequest(url: url)
        request.httpMethod = method
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        if let token = token { request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization") }
        if let body = body { request.httpBody = try JSONSerialization.data(withJSONObject: body) }
        let (data, response) = try await transport.data(for: request)
        guard let http = response as? HTTPURLResponse,
              let envelope = try JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            throw MobileError(message: "服务端响应格式无效")
        }
        guard (200..<300).contains(http.statusCode), envelope["code"] as? Int == 0 else {
            throw MobileError(message: envelope["msg"] as? String ?? "请求失败（HTTP \(http.statusCode)）")
        }
        return envelope["data"] ?? [:]
    }
    func session() async throws -> MobileSession {
        guard let value = try SessionKeychain.load() else { throw MobileError(message: "请先登录") }
        if value.expiresAt > Date().timeIntervalSince1970 + 60 { return value }
        if let existing = refreshTask { return try await existing.value }
        let task = Task { () throws -> MobileSession in
            let data = try await self.request(value.server, "/api/v1/auth/refresh", method: "POST",
                body: ["refresh_token": value.refreshToken]) as? [String: Any] ?? [:]
            guard let access = data["access_token"] as? String, let refresh = data["refresh_token"] as? String else {
                throw MobileError(message: "刷新登录状态失败，请重新登录")
            }
            var next = value
            next.accessToken = access; next.refreshToken = refresh
            next.expiresAt = Date().timeIntervalSince1970 + (data["expires_in"] as? Double ?? 0)
            guard try SessionKeychain.load()?.refreshToken == value.refreshToken else {
                throw MobileError(message: "账号已退出或切换")
            }
            try SessionKeychain.save(next)
            return next
        }
        refreshTask = task
        defer { refreshTask = nil }
        return try await task.value
    }
    func authed(_ path: String, method: String = "GET", body: [String: Any]? = nil) async throws -> Any {
        let current = try await session()
        return try await request(current.server, path, method: method, body: body, token: current.accessToken)
    }
    func login(server: String, identifier: String, password: String, deviceName: String,
               systemVersion: String, version: String, uuid: String) async throws {
        let data = try await request(server, "/api/v1/auth/login", method: "POST",
            body: ["identifier": identifier, "password": password, "device_name": deviceName]) as? [String: Any] ?? [:]
        guard let access = data["access_token"] as? String, let refresh = data["refresh_token"] as? String else {
            throw MobileError(message: "登录响应缺少令牌")
        }
        let rawUser = data["user"] as? [String: Any] ?? [:]
        let user = rawUser.reduce(into: [String: String]()) {
            if !($1.value is NSNull) { $0[$1.key] = String(describing: $1.value) }
        }
        let device = try await request(server, "/api/v1/devices", method: "POST", body: [
            "device_name": deviceName, "device_type": "ios", "device_uuid": uuid,
            "system_version": systemVersion, "client_version": version,
            "lan_ip": "", "public_ip": "", "service_port": 0, "rdp_enabled": false,
            "remote_access": NSNull(), "capabilities": ["punch_signal_ws_v1"]
        ], token: access) as? [String: Any] ?? [:]
        guard let id = (device["id"] as? NSNumber ?? device["device_id"] as? NSNumber)?.int64Value else {
            throw MobileError(message: "设备注册响应缺少设备编号")
        }
        try SessionKeychain.save(MobileSession(server: server, accessToken: access, refreshToken: refresh,
            expiresAt: Date().timeIntervalSince1970 + (data["expires_in"] as? Double ?? 0),
            user: user, deviceID: id, deviceUUID: uuid))
    }
}

enum MobileVersion {
    static func compare(_ lhs: String, _ rhs: String) -> ComparisonResult {
        func components(_ input: String) -> [Int] {
            let base = input.trimmingCharacters(in: .whitespacesAndNewlines)
                .replacingOccurrences(of: "^v", with: "", options: .regularExpression)
                .split(whereSeparator: { $0 == "-" || $0 == "+" }).first ?? ""
            return base.split(separator: ".").map { Int($0) ?? 0 }
        }
        let left = components(lhs), right = components(rhs)
        for index in 0..<max(left.count, right.count) {
            let a = index < left.count ? left[index] : 0
            let b = index < right.count ? right[index] : 0
            if a != b { return a < b ? .orderedAscending : .orderedDescending }
        }
        return .orderedSame
    }
}

enum MobileDiagnostics {
    private static let queue = DispatchQueue(label: "top.p2premote.mobile.log")
    private static func file() throws -> URL {
        #if targetEnvironment(simulator)
        let directory = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first
        #else
        let directory = FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: "group.top.p2premote.mobile")
        #endif
        guard let directory = directory else { throw MobileError(message: "共享诊断目录不可用，请检查 App Group 配置") }
        return directory.appendingPathComponent("diagnostics.log")
    }
    static func append(_ message: String) {
        queue.sync {
            do {
                let url = try file()
                if !FileManager.default.fileExists(atPath: url.path) { try Data().write(to: url) }
                let handle = try FileHandle(forWritingTo: url)
                defer { try? handle.close() }
                if try handle.seekToEnd() > 256 * 1024 {
                    try handle.truncate(atOffset: 0)
                    try handle.seek(toOffset: 0)
                }
                try handle.write(contentsOf: Data("\(Date()) \(message)\n".utf8))
            } catch { NSLog("Cannot write p2pRemote diagnostics: %@", error.localizedDescription) }
        }
    }
    static func read() throws -> String {
        try queue.sync {
            let url = try file()
            if FileManager.default.fileExists(atPath: url.path) { return try String(contentsOf: url, encoding: .utf8) }
            return ""
        }
    }
    static func clear() throws { try queue.sync { try Data().write(to: file(), options: .atomic) } }
}
