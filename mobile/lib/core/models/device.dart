/// 设备所属操作系统平台枚举，与原 Android 端 DevicePlatform 对齐并补充 iOS。
enum DevicePlatformKind {
  windows11,
  windows10,
  windows7,
  windows,
  macos,
  ubuntu,
  kylin,
  uos,
  deepin,
  linux,
  android,
  ios,
  unknown,
}

/// 远程桌面/VNC 访问配置。
class RemoteAccessInfo {
  const RemoteAccessInfo({
    this.enabled = false,
    this.protocol = '',
    this.port = 0,
  });

  final bool enabled;
  final String protocol;
  final int port;

  factory RemoteAccessInfo.fromMap(Map<String, dynamic>? map) {
    if (map == null) return const RemoteAccessInfo();
    return RemoteAccessInfo(
      enabled: map['enabled'] == true,
      protocol: '${map['protocol'] ?? ''}'.toLowerCase(),
      port: (map['port'] as num?)?.toInt() ?? 0,
    );
  }

  bool get isVnc => protocol == 'vnc';
}

/// 设备列表项数据模型。
class DeviceItem {
  const DeviceItem({
    required this.id,
    required this.uuid,
    required this.name,
    required this.alias,
    required this.type,
    required this.status,
    required this.systemVersion,
    required this.clientVersion,
    this.lanIp = '',
    required this.publicIp,
    required this.wakeAvailable,
    required this.remoteAccess,
  });

  final int id;
  final String uuid;
  final String name;
  final String alias;
  final String type;
  final String status;
  final String systemVersion;
  final String clientVersion;
  final String lanIp;
  final String publicIp;
  final bool wakeAvailable;
  final RemoteAccessInfo remoteAccess;

  factory DeviceItem.fromMap(Map<String, dynamic> map) {
    final rawRemote = map['remote_access'];
    return DeviceItem(
      id: (map['device_id'] as num?)?.toInt() ?? 0,
      uuid: '${map['device_uuid'] ?? ''}',
      name: '${map['device_name'] ?? ''}',
      alias: '${map['device_alias'] ?? ''}',
      type: '${map['device_type'] ?? ''}'.toLowerCase(),
      status: '${map['status'] ?? ''}'.toLowerCase(),
      systemVersion: '${map['system_version'] ?? ''}',
      clientVersion: '${map['client_version'] ?? ''}',
      lanIp: '${map['lan_ip'] ?? ''}',
      publicIp: '${map['public_ip'] ?? ''}',
      wakeAvailable: map['wake_available'] == true,
      remoteAccess: rawRemote is Map
          ? RemoteAccessInfo.fromMap(Map<String, dynamic>.from(rawRemote))
          : const RemoteAccessInfo(),
    );
  }

  bool get isOnline => status == 'online';

  /// 手机端（Android/iOS）仅可主动发起连接，不能作为被控端。
  bool get isMobile => type == 'android' || type == 'ios';

  String displayName(String fallback) {
    if (alias.trim().isNotEmpty) return alias.trim();
    if (name.trim().isNotEmpty) return name.trim();
    return fallback;
  }

  DevicePlatformKind get platform => detectPlatform(type, systemVersion);

  /// 识别设备操作系统平台。
  static DevicePlatformKind detectPlatform(
      String deviceType, String systemVersion) {
    final value = '$deviceType $systemVersion'.toLowerCase();
    if (_containsAny(value, const ['android', '安卓'])) {
      return DevicePlatformKind.android;
    }
    if (deviceType.toLowerCase() == 'ios' ||
        _containsAny(value, const ['iphone', 'ipad', 'ios '])) {
      return DevicePlatformKind.ios;
    }
    if (_containsAny(value, const ['mac os', 'macos', 'os x', 'darwin'])) {
      return DevicePlatformKind.macos;
    }
    if (_containsAny(value, const ['kylin', '麒麟'])) {
      return DevicePlatformKind.kylin;
    }
    if (_containsAny(value, const ['deepin', '深度'])) {
      return DevicePlatformKind.deepin;
    }
    if (_containsAny(value, const ['uos', '统信'])) {
      return DevicePlatformKind.uos;
    }
    if (value.contains('ubuntu')) {
      return DevicePlatformKind.ubuntu;
    }
    if (_containsAny(value, const [
      'windows',
      'win7',
      'win 7',
      'win10',
      'win 10',
      'win11',
      'win 11',
    ])) {
      if (_containsAny(value, const ['windows 11', 'windows11', 'win 11', 'win11'])) {
        return DevicePlatformKind.windows11;
      }
      if (_containsAny(value, const ['windows 10', 'windows10', 'win 10', 'win10'])) {
        return DevicePlatformKind.windows10;
      }
      if (_containsAny(value, const ['windows 7', 'windows7', 'win 7', 'win7'])) {
        return DevicePlatformKind.windows7;
      }
      return DevicePlatformKind.windows;
    }
    if (_containsAny(value, const [
      'linux',
      'debian',
      'fedora',
      'centos',
      'red hat',
      'arch',
      'opensuse',
    ])) {
      return DevicePlatformKind.linux;
    }
    return DevicePlatformKind.unknown;
  }

  static String platformLabel(DevicePlatformKind kind) {
    switch (kind) {
      case DevicePlatformKind.windows11:
        return 'Windows 11';
      case DevicePlatformKind.windows10:
        return 'Windows 10';
      case DevicePlatformKind.windows7:
        return 'Windows 7';
      case DevicePlatformKind.windows:
        return 'Windows';
      case DevicePlatformKind.macos:
        return 'macOS';
      case DevicePlatformKind.ubuntu:
        return 'Ubuntu';
      case DevicePlatformKind.kylin:
        return 'Kylin';
      case DevicePlatformKind.uos:
        return 'UOS';
      case DevicePlatformKind.deepin:
        return 'Deepin';
      case DevicePlatformKind.linux:
        return 'Linux';
      case DevicePlatformKind.android:
        return 'Android';
      case DevicePlatformKind.ios:
        return 'iOS';
      case DevicePlatformKind.unknown:
        return 'Unknown';
    }
  }

  static bool _containsAny(String value, List<String> needles) {
    for (final needle in needles) {
      if (value.contains(needle)) return true;
    }
    return false;
  }
}
