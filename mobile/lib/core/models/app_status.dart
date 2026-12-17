import 'tunnel_state.dart';

/// 应用全局状态模型（来自原生 Status 命令）。
class AppStatus {
  const AppStatus({
    this.loggedIn = false,
    this.username = '',
    this.deviceId,
    this.deviceUuid = '',
    this.clientVersion = '',
    this.memberLevel = 'free',
    this.isPro = false,
    this.memberExpireTime = '',
    this.trialExpireTime = '',
    this.trialRemainingDays,
    this.presence = 'disconnected',
    this.notificationGranted = true,
    this.vpnSupported = true,
    this.selectedDeviceId,
    this.tunnel = TunnelSnapshot.empty,
  });

  final bool loggedIn;
  final String username;
  final int? deviceId;
  final String deviceUuid;
  final String clientVersion;
  final String memberLevel;
  final bool isPro;
  final String memberExpireTime;
  final String trialExpireTime;
  final int? trialRemainingDays;
  final String presence;
  final bool notificationGranted;
  final bool vpnSupported;
  final int? selectedDeviceId;
  final TunnelSnapshot tunnel;

  static const empty = AppStatus();

  bool get isPresenceConnected => presence == 'connected';

  factory AppStatus.fromMap(Map<String, dynamic> map) {
    final rawTunnel = map['mobile_tunnel'];
    final selectedId = (map['selected_device_id'] as num?)?.toInt();
    return AppStatus(
      loggedIn: map['logged_in'] == true,
      username: '${map['username'] ?? ''}',
      deviceId: (map['device_id'] as num?)?.toInt(),
      deviceUuid: '${map['device_uuid'] ?? ''}',
      clientVersion: '${map['client_version'] ?? ''}',
      memberLevel: '${map['member_level'] ?? 'free'}',
      isPro: map['is_pro'] == true,
      memberExpireTime: '${map['member_expire_time'] ?? ''}',
      trialExpireTime: '${map['trial_expire_time'] ?? ''}',
      trialRemainingDays: (map['trial_remaining_days'] as num?)?.toInt(),
      presence: '${map['presence'] ?? 'disconnected'}',
      notificationGranted: map['notification_granted'] != false,
      vpnSupported: map['vpn_supported'] != false,
      selectedDeviceId: (selectedId != null && selectedId > 0) ? selectedId : null,
      tunnel: rawTunnel is Map
          ? TunnelSnapshot.fromMap(Map<String, dynamic>.from(rawTunnel))
          : TunnelSnapshot.empty,
    );
  }

  AppStatus copyWith({
    String? presence,
    TunnelSnapshot? tunnel,
    int? selectedDeviceId,
  }) {
    return AppStatus(
      loggedIn: loggedIn,
      username: username,
      deviceId: deviceId,
      deviceUuid: deviceUuid,
      clientVersion: clientVersion,
      memberLevel: memberLevel,
      isPro: isPro,
      memberExpireTime: memberExpireTime,
      trialExpireTime: trialExpireTime,
      trialRemainingDays: trialRemainingDays,
      presence: presence ?? this.presence,
      notificationGranted: notificationGranted,
      vpnSupported: vpnSupported,
      selectedDeviceId: selectedDeviceId ?? this.selectedDeviceId,
      tunnel: tunnel ?? this.tunnel,
    );
  }
}

/// 版本检查策略。
class VersionPolicy {
  const VersionPolicy({
    required this.latestVersion,
    required this.minSupportedVersion,
    required this.releaseNotes,
    required this.forceUpdate,
    required this.hasUpdate,
    this.downloadUrl = '',
  });

  final String latestVersion;
  final String minSupportedVersion;
  final String releaseNotes;
  final bool forceUpdate;
  final bool hasUpdate;
  final String downloadUrl;

  factory VersionPolicy.fromMap(Map<String, dynamic> map) {
    return VersionPolicy(
      latestVersion: '${map['latest_version'] ?? ''}',
      minSupportedVersion: '${map['min_supported_version'] ?? ''}',
      releaseNotes: '${map['release_notes'] ?? ''}',
      forceUpdate: map['force_update'] == true,
      hasUpdate: map['has_update'] == true,
      downloadUrl: '${map['download_url'] ?? ''}'.trim(),
    );
  }
}

/// 手机端连接偏好（仅保留 IPv6 优先与 TCP 优先）。
class ConnectionPreferences {
  const ConnectionPreferences({
    required this.preferIpv6,
    required this.preferTcp,
  });

  final bool preferIpv6;
  final bool preferTcp;

  factory ConnectionPreferences.fromMap(Map<String, dynamic> map) {
    return ConnectionPreferences(
      preferIpv6: map['prefer_ipv6'] == true,
      preferTcp: map['prefer_tcp'] == true,
    );
  }

  Map<String, dynamic> toMap() => {
        'prefer_ipv6': preferIpv6,
        'prefer_tcp': preferTcp,
      };
}

/// 将服务端返回的 ISO-8601 时间字符串格式化为易读的本地时间（YYYY-MM-DD HH:mm）。
String formatDateTimeLabel(String raw) {
  final trimmed = raw.trim();
  if (trimmed.isEmpty) return '';
  if (RegExp(r'^\d{4}-\d{2}-\d{2}$').hasMatch(trimmed)) {
    return trimmed;
  }
  final parsed = DateTime.tryParse(trimmed);
  if (parsed == null) return trimmed;
  final local = parsed.toLocal();
  final y = local.year.toString().padLeft(4, '0');
  final m = local.month.toString().padLeft(2, '0');
  final d = local.day.toString().padLeft(2, '0');
  final hh = local.hour.toString().padLeft(2, '0');
  final mm = local.minute.toString().padLeft(2, '0');
  return '$y-$m-$d $hh:$mm';
}
