import UIKit
import Flutter
import NetworkExtension

@UIApplicationMain
@objc class AppDelegate: FlutterAppDelegate {
  private var mobile: IOSMobileClient?
  override func application(
    _ application: UIApplication,
    didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]?
  ) -> Bool {
    GeneratedPluginRegistrant.register(with: self)
    if let controller = window?.rootViewController as? FlutterViewController {
      let client = IOSMobileClient(controller: controller)
      mobile = client
      FlutterMethodChannel(name: "top.p2premote/mobile", binaryMessenger: controller.binaryMessenger)
        .setMethodCallHandler { call, result in client.handle(call, result: result) }
      FlutterEventChannel(name: "top.p2premote/mobile-events", binaryMessenger: controller.binaryMessenger)
        .setStreamHandler(client)
    }
    return super.application(application, didFinishLaunchingWithOptions: launchOptions)
  }
}

@MainActor
final class IOSMobileClient: NSObject, FlutterStreamHandler {
  private weak var controller: UIViewController?
  private let api = MobileAPI()
  private var sink: FlutterEventSink?
  private var manager: NETunnelProviderManager?
  private var tunnel: [String: Any] = [:]
  private var statusObserver: NSObjectProtocol?
  private var timer: Timer?
  private var presence: URLSessionWebSocketTask?
  private var pingTimer: Timer?
  private var presenceState = "disconnected"
  private var presenceGeneration = 0
  private var updateRequired = false
  private var sessionResumed = false
  private let version = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "1.14.1"

  init(controller: UIViewController) {
    self.controller = controller
    super.init()
    statusObserver = NotificationCenter.default.addObserver(forName: .NEVPNStatusDidChange,
      object: nil, queue: .main) { [weak self] _ in Task { @MainActor in self?.updateVPNStatus() } }
    Task { await loadManager() }
  }
  deinit {
    if let observer = statusObserver { NotificationCenter.default.removeObserver(observer) }
    timer?.invalidate(); pingTimer?.invalidate(); presence?.cancel(with: .goingAway, reason: nil)
  }
  func onListen(withArguments arguments: Any?, eventSink events: @escaping FlutterEventSink) -> FlutterError? {
    sink = events
    emit("tunnel", tunnel)
    timer = Timer.scheduledTimer(withTimeInterval: 2, repeats: true) { [weak self] _ in
      Task { @MainActor in self?.queryTunnel() }
    }
    return nil
  }
  func onCancel(withArguments arguments: Any?) -> FlutterError? { sink = nil; timer?.invalidate(); timer = nil; return nil }
  private func emit(_ kind: String, _ data: [String: Any]) {
    if let raw = try? JSONSerialization.data(withJSONObject: ["kind": kind, "data": data]),
       let json = String(data: raw, encoding: .utf8) { sink?(json) }
  }
  func handle(_ call: FlutterMethodCall, result: @escaping FlutterResult) {
    guard call.method == "command", let raw = call.arguments as? String,
      let bytes = raw.data(using: .utf8), let request = try? JSONSerialization.jsonObject(with: bytes) as? [String: Any],
      let type = request["t"] as? String else { result(FlutterMethodNotImplemented); return }
    let data = request["c"] as? [String: Any] ?? [:]
    Task {
      do {
        let value = try await execute(type, data)
        let encoded = try JSONSerialization.data(withJSONObject: ["t": "CommandResponse",
          "c": ["ok": true, "data": value ?? NSNull()]])
        result(String(data: encoded, encoding: .utf8))
      } catch { result(FlutterError(code: "COMMAND_FAILED", message: error.localizedDescription, details: nil)) }
    }
  }
  private func execute(_ type: String, _ data: [String: Any]) async throws -> Any? {
    let saved = try SessionKeychain.load()
    let server = data["server_url"] as? String ?? saved?.server ?? MobileAPI.defaultServer
    func text(_ key: String) -> String { data[key] as? String ?? "" }
    switch type {
    case "Status":
      var value: [String: Any] = ["logged_in": saved != nil, "client_version": version,
        "mobile_tunnel": tunnel, "presence": presenceState,
        "selected_device_id": UserDefaults.standard.integer(forKey: "selected_device_id")]
      #if targetEnvironment(simulator)
      value["vpn_supported"] = false
      #else
      value["vpn_supported"] = true
      #endif
      if let saved = saved {
        value["device_id"] = saved.deviceID; value["device_uuid"] = saved.deviceUUID
        saved.user.forEach { value[$0.key] = $0.value }
      }
      return value
    case "CheckVersion":
      let p = try await api.request(server, "/api/v1/client/version-policy?target=ios") as? [String: Any] ?? [:]
      let latest = p["latest_version"] as? String ?? ""
      let minimum = p["min_supported_version"] as? String ?? ""
      guard !latest.isEmpty && !minimum.isEmpty else { throw MobileError(message: "版本策略响应缺少版本号") }
      let force = MobileVersion.compare(version, minimum) == .orderedAscending
      updateRequired = force
      if force { sessionResumed = false; manager?.connection.stopVPNTunnel(); stopPresence() }
      return ["latest_version": latest, "min_supported_version": minimum,
        "release_notes": p["release_notes"] ?? "", "force_update": force,
        "has_update": MobileVersion.compare(version, latest) == .orderedAscending]
    case "Login":
      let policy = (try? await execute("CheckVersion", data)) as? [String: Any] ?? [:]
      if policy["force_update"] as? Bool == true { throw MobileError(message: "当前版本需要更新") }
      let uuid = UserDefaults.standard.string(forKey: "device_uuid") ?? UUID().uuidString.lowercased()
      UserDefaults.standard.set(uuid, forKey: "device_uuid")
      try await api.login(server: server, identifier: text("identifier"), password: text("password"),
        deviceName: UIDevice.current.name, systemVersion: "iOS \(UIDevice.current.systemVersion)", version: version, uuid: uuid)
      return nil
    case "ResumeSession": sessionResumed = true; try await startPresence(); return true
    case "GetDeviceList":
      let list = try await api.authed("/api/v1/devices") as? [[String: Any]] ?? []
      return list.map { d -> [String: Any] in
        var item = d
        item["device_id"] = d["device_id"] ?? d["id"]
        return item
      }
    case "WakeDevice":
      let result = try await api.authed("/api/v1/devices/\(data["device_id"] ?? 0)/wake", method: "POST") as? [String: Any] ?? [:]
      return result["status"] ?? "send_failed"
    case "SelectDevice":
      UserDefaults.standard.set(data["device_id"], forKey: "selected_device_id")
      return nil
    case "UpdateDeviceAlias":
      return try await api.authed("/api/v1/devices/\(data["device_id"] ?? 0)/alias", method: "PUT", body: ["alias": text("alias")])
    case "SendVerificationCode":
      return try await api.request(server, "/api/v1/auth/verification-code", method: "POST", body: ["email": text("email"), "code_type": text("purpose")])
    case "RegisterByEmailCode":
      var body: [String: Any] = ["username": text("username"), "email": text("email"), "password": text("password"), "verification_code": text("verification_code")]
      if !text("invite_code").isEmpty { body["invite_code"] = text("invite_code") }
      return try await api.request(server, "/api/v1/auth/register/email", method: "POST", body: body)
    case "ResetPasswordByEmailCode":
      return try await api.request(server, "/api/v1/auth/reset-password", method: "POST", body: [
        "email": text("email"), "new_password": text("new_password"), "verification_code": text("verification_code")])
    case "GetConnectionPreferences":
      return ["prefer_ipv6": UserDefaults.standard.bool(forKey: "prefer_ipv6"), "prefer_tcp": UserDefaults.standard.bool(forKey: "prefer_tcp")]
    case "SaveConnectionPreferences":
      UserDefaults.standard.set(data["prefer_ipv6"] as? Bool ?? false, forKey: "prefer_ipv6")
      UserDefaults.standard.set(data["prefer_tcp"] as? Bool ?? false, forKey: "prefer_tcp")
      return nil
    case "StartActiveTunnelJob":
      #if targetEnvironment(simulator)
      throw MobileError(message: "iOS 模拟器不支持 VPN 隧道，请使用 iPhone 或 iPad 测试连接")
      #else
      try await startTunnel(data)
      return nil
      #endif
    case "DisconnectActiveTunnel": manager?.connection.stopVPNTunnel(); return nil
    case "TestTunnelSpeed":
      try sendToProvider(["command": "speed"])
      return nil
    case "OpenDownloadPage":
      if let url = URL(string: "https://www.p2premote.top/#download") { await UIApplication.shared.open(url) }
      return nil
    case "ShareDiagLog":
      let log = FileManager.default.temporaryDirectory.appendingPathComponent("p2premote-diagnostics.txt")
      var diagnostics = "p2pRemote iOS \(version)\n"
      diagnostics += try MobileDiagnostics.read()
      let snapshot = try JSONSerialization.data(withJSONObject: tunnel, options: [.prettyPrinted, .sortedKeys])
      diagnostics += "\n" + (String(data: snapshot, encoding: .utf8) ?? "")
      try Data(diagnostics.utf8).write(to: log)
      let sheet = UIActivityViewController(activityItems: [log], applicationActivities: nil)
      sheet.popoverPresentationController?.sourceView = controller?.view
      controller?.present(sheet, animated: true)
      return nil
    case "ClearDiagLog": try MobileDiagnostics.clear(); return nil
    case "Logout":
      sessionResumed = false
      manager?.connection.stopVPNTunnel(); stopPresence(); SessionKeychain.clear(); tunnel = [:]
      return nil
    default: throw MobileError(message: "未知手机端操作：\(type)")
    }
  }
  private func loadManager() async {
    do {
      manager = try await NETunnelProviderManager.loadAllFromPreferences().first { ($0.protocolConfiguration as? NETunnelProviderProtocol)?.providerBundleIdentifier == "top.p2premote.mobile.PacketTunnel" }
      updateVPNStatus()
    } catch { tunnel = ["state": "failed", "message": error.localizedDescription] }
  }
  private func startTunnel(_ target: [String: Any]) async throws {
    _ = try await api.session()
    if manager == nil { await loadManager() }
    let value = manager ?? NETunnelProviderManager()
    let config = NETunnelProviderProtocol()
    config.providerBundleIdentifier = "top.p2premote.mobile.PacketTunnel"
    config.serverAddress = "p2pRemote"
    var provider = target
    provider["prefer_ipv6"] = UserDefaults.standard.bool(forKey: "prefer_ipv6")
    provider["prefer_tcp"] = UserDefaults.standard.bool(forKey: "prefer_tcp")
    provider["client_version"] = version
    provider["device_name"] = UIDevice.current.name
    config.providerConfiguration = provider
    value.protocolConfiguration = config
    value.localizedDescription = "p2pRemote"
    value.isEnabled = true
    try await value.saveToPreferences()
    try await value.loadFromPreferences()
    stopPresence()
    manager = value
    do { try value.connection.startVPNTunnel() }
    catch { try? await startPresence(); throw error }
    UserDefaults.standard.set(target["peer_device_id"], forKey: "selected_device_id")
  }
  private func updateVPNStatus() {
    let state = manager?.connection.status ?? .disconnected
    switch state {
    case .connected: queryTunnel()
    case .connecting, .reasserting: tunnel["state"] = "preparing"; tunnel["message"] = "正在建立隧道"
    case .disconnecting: tunnel["state"] = "stopping"
    default:
      tunnel = ["state": "stopped"]
      if sessionResumed && !updateRequired && (try? SessionKeychain.load()) != nil && presence == nil { Task { try? await startPresence() } }
    }
    emit("tunnel", tunnel)
  }
  private func queryTunnel() {
    guard manager?.connection.status == .connected || manager?.connection.status == .reasserting else { return }
    try? sendToProvider(["command": "status"])
  }
  private func sendToProvider(_ payload: [String: Any]) throws {
    guard let session = manager?.connection as? NETunnelProviderSession else { throw MobileError(message: "VPN 尚未连接") }
    try session.sendProviderMessage(JSONSerialization.data(withJSONObject: payload)) { [weak self] data in
      guard let data = data, let value = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return }
      Task { @MainActor in
        if payload["command"] as? String == "speed" { self?.emit("speed_test", value) }
        else { self?.tunnel = value; self?.emit("tunnel", value) }
      }
    }
  }
  private func startPresence() async throws {
    if updateRequired || manager?.connection.status == .connected || manager?.connection.status == .connecting || presence != nil { return }
    let session = try await api.session()
    var components = URLComponents(string: session.server)
    components?.scheme = "wss"; components?.path = "/ws"
    components?.queryItems = [URLQueryItem(name: "device_id", value: String(session.deviceID)), URLQueryItem(name: "device_uuid", value: session.deviceUUID)]
    guard let url = components?.url else { throw MobileError(message: "服务器地址无效") }
    var request = URLRequest(url: url)
    request.setValue("Bearer \(session.accessToken)", forHTTPHeaderField: "Authorization")
    presenceGeneration += 1
    let generation = presenceGeneration
    let socket = URLSession.shared.webSocketTask(with: request)
    presence = socket; presenceState = "connecting"; socket.resume()
    let ping: () -> Void = { [weak self, weak socket] in
      socket?.sendPing { error in
        Task { @MainActor in
          guard let self = self, self.presenceGeneration == generation else { return }
          self.presenceState = error == nil ? "connected" : "disconnected"
          self.emit("presence", ["state": self.presenceState])
        }
      }
    }
    ping()
    pingTimer = Timer.scheduledTimer(withTimeInterval: 15, repeats: true) { _ in ping() }
    Task { [weak self] in
      do { while self?.presenceGeneration == generation { _ = try await socket.receive() } }
      catch {
        guard let self = self, self.presenceGeneration == generation else { return }
        self.stopPresence()
        try? await Task.sleep(nanoseconds: 5_000_000_000)
        if (try? SessionKeychain.load()) != nil { try? await self.startPresence() }
      }
    }
  }
  private func stopPresence() {
    presenceGeneration += 1
    presence?.cancel(with: .goingAway, reason: nil); presence = nil
    pingTimer?.invalidate(); pingTimer = nil; presenceState = "disconnected"
  }
}
