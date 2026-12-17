import 'dart:async';
import 'package:flutter/material.dart';

import '../i18n/app_strings.dart';
import '../models/app_status.dart';
import '../models/device.dart';
import '../models/tunnel_state.dart';
import '../services/mobile_bridge.dart';

/// 手机端全局状态控制器，集中管理会话、设备列表、隧道状态、测速与界面偏好。
class MobileController extends ChangeNotifier {
  MobileController({required this.bridge});

  final MobileBridge bridge;

  AppStatus _status = AppStatus.empty;
  TunnelSnapshot _tunnel = TunnelSnapshot.empty;
  SpeedTestResult _speed = SpeedTestResult.idle;
  List<DeviceItem> _devices = const [];
  VersionPolicy? _updatePolicy;

  bool _loading = true;
  bool _busy = false;
  bool _refreshingSilently = false;
  bool _forcedUpdate = false;
  bool _disposed = false;
  String? _error;
  int _currentTab = 0;
  int? _selectedDeviceId;

  ThemeMode _themeMode = ThemeMode.system;
  AppLanguage _language = AppLanguage.system;

  StreamSubscription<MobileEvent>? _eventSub;
  Timer? _pollingTimer;

  // ---- 只读状态访问器 ----

  AppStatus get status => _status;
  TunnelSnapshot get tunnel => _tunnel;
  SpeedTestResult get speed => _speed;
  List<DeviceItem> get devices => _devices;
  VersionPolicy? get updatePolicy => _updatePolicy;
  bool get loading => _loading;
  bool get busy => _busy;
  bool get forcedUpdate => _forcedUpdate;
  String? get error => _error;
  int get currentTab => _currentTab;
  int? get selectedDeviceId => _selectedDeviceId;
  ThemeMode get themeMode => _themeMode;
  AppLanguage get language => _language;

  Locale? get locale {
    switch (_language) {
      case AppLanguage.zh:
        return const Locale('zh');
      case AppLanguage.en:
        return const Locale('en');
      case AppLanguage.system:
        return null;
    }
  }

  /// 当前选中的目标桌面设备。
  DeviceItem? get selectedDevice {
    final targetId = _selectedDeviceId;
    if (targetId == null) return null;
    for (final device in _devices) {
      if (device.id == targetId) return device;
    }
    return null;
  }

  /// 当前本机对应的设备记录（用于预填本机别名）。
  DeviceItem? get currentDevice {
    final selfId = _status.deviceId;
    if (selfId == null) return null;
    for (final device in _devices) {
      if (device.id == selfId) return device;
    }
    return null;
  }

  /// 按在线优先排序后的设备列表。
  List<DeviceItem> get sortedDevices {
    final copy = List<DeviceItem>.from(_devices);
    copy.sort((a, b) {
      final onlineDiff = (b.isOnline ? 1 : 0).compareTo(a.isOnline ? 1 : 0);
      if (onlineDiff != 0) return onlineDiff;
      final mobileDiff = (a.isMobile ? 1 : 0).compareTo(b.isMobile ? 1 : 0);
      if (mobileDiff != 0) return mobileDiff;
      return a.displayName('').compareTo(b.displayName(''));
    });
    return copy;
  }

  int get onlineDeviceCount => _devices.where((d) => d.isOnline).length;

  // ---- 生命周期管理 ----

  void start() {
    _eventSub?.cancel();
    _eventSub = bridge.watchEvents().listen(
      _handleEvent,
      onError: (Object err) {
        _error = _formatError(err);
        _notify();
      },
    );
    initialize();
    _pollingTimer?.cancel();
    _pollingTimer = Timer.periodic(const Duration(seconds: 10), (_) {
      if (_status.loggedIn && !_busy && !_forcedUpdate) {
        refreshSilently();
      }
    });
  }

  void _handleEvent(MobileEvent event) {
    if (_disposed) return;
    switch (event.kind) {
      case 'session_revoked':
        _clearSession();
        _notify();
        break;
      case 'tunnel':
        _tunnel = TunnelSnapshot.fromMap(event.data);
        if (!_tunnel.isConnected && !_speed.running) {
          _speed = SpeedTestResult.idle;
        }
        _notify();
        break;
      case 'speed_test':
        _speed = SpeedTestResult.fromMap(event.data);
        _notify();
        break;
      case 'presence':
        final nextPresence = '${event.data['state'] ?? 'disconnected'}';
        _status = _status.copyWith(presence: nextPresence);
        _notify();
        break;
    }
  }

  /// 初始化会话状态、版本策略和设备列表。
  Future<void> initialize() async {
    _loading = true;
    _error = null;
    _notify();
    try {
      final fetchedStatus = await bridge.fetchStatus();
      _status = fetchedStatus;
      _selectedDeviceId = fetchedStatus.selectedDeviceId;
      if (fetchedStatus.tunnel.rawState != 'idle') {
        _tunnel = fetchedStatus.tunnel;
      }

      try {
        await checkVersion();
      } catch (_) {
        // 登录时原生层会再次校验版本策略，启动阶段网络异常不阻塞进入界面。
      }

      if (!_forcedUpdate && _status.loggedIn) {
        await bridge.resumeSession();
        await refresh();
      }
    } catch (err) {
      _error = _formatError(err);
    } finally {
      _loading = false;
      _notify();
    }
  }

  /// 刷新设备列表与最新状态快照。
  Future<void> refresh() async {
    final generation = _sessionGeneration;
    final latestStatus = await bridge.fetchStatus();
    if (_disposed || generation != _sessionGeneration) return;
    if (!latestStatus.loggedIn) {
      _clearSession();
      _notify();
      return;
    }
    final devices = await bridge.fetchDevices();
    if (_disposed || generation != _sessionGeneration) return;
    _devices = devices;
    _status = latestStatus;
    if (latestStatus.selectedDeviceId != null) {
      _selectedDeviceId = latestStatus.selectedDeviceId;
    }
    if (latestStatus.tunnel.rawState != 'idle') {
      _tunnel = latestStatus.tunnel;
    }
    _notify();
  }

  /// 后台静默刷新：不占用用户操作互斥锁，也不触发顶部加载条闪烁。
  Future<void> refreshSilently() async {
    if (_refreshingSilently || _busy || _disposed || !_status.loggedIn) return;
    _refreshingSilently = true;
    try {
      await refresh();
    } catch (_) {
      // 定时轮询的网络抖动静默忽略，避免打断用户当前操作。
    } finally {
      _refreshingSilently = false;
    }
  }

  /// 检查版本更新策略。
  Future<VersionPolicy> checkVersion() async {
    final policy = await bridge.checkVersion();
    if (_disposed) return policy;
    _forcedUpdate = policy.forceUpdate;
    _updatePolicy = policy.hasUpdate ? policy : null;
    _notify();
    return policy;
  }

  /// 响应应用回到前台，静默刷新最新状态。
  void handleAppResumed() {
    if (!_loading && !_busy && !_forcedUpdate && _status.loggedIn) {
      refreshSilently();
    }
  }

  // ---- 业务操作 ----

  Future<void> runAction(Future<void> Function() action) async {
    if (_busy) return;
    _busy = true;
    _error = null;
    _notify();
    try {
      await action();
    } catch (err) {
      _error = _formatError(err);
    } finally {
      _busy = false;
      _notify();
    }
  }

  void setTab(int index) {
    if (_currentTab == index) return;
    _currentTab = index;
    _notify();
  }

  void clearError() {
    if (_error == null) return;
    _error = null;
    _notify();
  }

  void dismissUpdateBanner() {
    if (_updatePolicy == null) return;
    _updatePolicy = null;
    _notify();
  }

  void setThemeMode(ThemeMode mode) {
    if (_themeMode == mode) return;
    _themeMode = mode;
    _notify();
  }

  void setLanguage(AppLanguage language) {
    if (_language == language) return;
    _language = language;
    _notify();
  }

  /// 选择连接目标设备并切换到连接页。
  Future<void> selectTargetDevice(DeviceItem device) async {
    if (device.id == _status.deviceId || device.isMobile || _tunnel.isActive) {
      return;
    }
    await runAction(() async {
      await bridge.selectDevice(device.id);
      _selectedDeviceId = device.id;
      _currentTab = 0;
    });
  }

  /// 发起或断开隧道连接。
  Future<void> toggleTunnel(String fallbackDeviceName) async {
    if (_tunnel.isActive) {
      await runAction(() async {
        await bridge.disconnectActiveTunnel();
      });
      return;
    }
    final target = selectedDevice;
    if (target == null || !target.isOnline || !_status.vpnSupported) return;
    await runAction(() async {
      _speed = SpeedTestResult.idle;
      await bridge.startActiveTunnel(
        peerDeviceId: target.id,
        peerDeviceUuid: target.uuid,
        peerDeviceName: target.displayName(fallbackDeviceName),
      );
    });
  }

  /// 执行隧道测速。
  Future<void> runSpeedTest() async {
    await runAction(() async {
      _speed = const SpeedTestResult(running: true);
      _notify();
      try {
        await bridge.testTunnelSpeed();
      } catch (_) {
        _speed = SpeedTestResult.idle;
        _notify();
        rethrow;
      }
    });
  }

  /// 唤醒离线设备，返回结果状态字符串（'sent' 表示成功）。
  Future<String?> wakeDevice(DeviceItem device) async {
    String? result;
    await runAction(() async {
      result = await bridge.wakeDevice(device.id);
      if (result != 'sent') {
        throw Exception('唤醒失败：$result');
      }
    });
    return result;
  }

  /// 更新本机别名并刷新设备列表。
  Future<bool> updateCurrentDeviceAlias(String alias) async {
    final selfId = _status.deviceId;
    if (selfId == null) return false;
    var ok = false;
    await runAction(() async {
      await bridge.updateDeviceAlias(selfId, alias);
      await refresh();
      ok = true;
    });
    return ok;
  }

  /// 退出登录并清空本地内存状态。
  Future<void> logout() async {
    await runAction(() async {
      await bridge.logout();
      _clearSession();
    });
  }

  int _sessionGeneration = 0;
  void _clearSession() {
    _sessionGeneration++;
    _status = AppStatus.empty;
    _tunnel = TunnelSnapshot.empty;
    _speed = SpeedTestResult.idle;
    _devices = const [];
    _selectedDeviceId = null;
    _currentTab = 0;
  }

  String _formatError(Object err) => '$err'.replaceFirst('Exception: ', '');

  void _notify() {
    if (!_disposed) notifyListeners();
  }

  @override
  void dispose() {
    _disposed = true;
    _pollingTimer?.cancel();
    _eventSub?.cancel();
    super.dispose();
  }
}
