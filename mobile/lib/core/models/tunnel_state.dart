/// 隧道生命周期阶段。
enum TunnelPhase {
  idle,
  requestingVpn,
  preparing,
  exchanging,
  punching,
  configuring,
  connecting,
  handshaking,
  waitingApproval,
  connected,
  degraded,
  stopping,
  stopped,
  failed,
}

/// 根据原生状态字符串解析隧道阶段。
TunnelPhase parseTunnelPhase(String? raw) {
  switch ((raw ?? '').toLowerCase()) {
    case 'requesting_vpn':
      return TunnelPhase.requestingVpn;
    case 'preparing':
      return TunnelPhase.preparing;
    case 'exchanging':
      return TunnelPhase.exchanging;
    case 'punching':
      return TunnelPhase.punching;
    case 'configuring':
      return TunnelPhase.configuring;
    case 'connecting':
      return TunnelPhase.connecting;
    case 'handshaking':
      return TunnelPhase.handshaking;
    case 'waiting_approval':
      return TunnelPhase.waitingApproval;
    case 'connected':
      return TunnelPhase.connected;
    case 'degraded':
      return TunnelPhase.degraded;
    case 'stopping':
      return TunnelPhase.stopping;
    case 'stopped':
      return TunnelPhase.stopped;
    case 'failed':
      return TunnelPhase.failed;
    default:
      return TunnelPhase.idle;
  }
}

/// 隧道状态快照，兼容 Android WgvpnService 与 iOS PacketTunnelProvider 广播字段。
class TunnelSnapshot {
  const TunnelSnapshot({
    this.rawState = 'idle',
    this.message = '',
    this.virtualIp = '',
    this.peerVirtualIp = '',
    this.exposedLan = '',
    this.network = '',
    this.latencyMs,
    this.rxBytes = 0,
    this.txBytes = 0,
    this.connectedAtMs,
    this.tcpRetryRecommended = false,
    this.symmetricNatHelpRecommended = false,
  });

  final String rawState;
  final String message;
  final String virtualIp;
  final String peerVirtualIp;
  final String exposedLan;
  final String network;
  final int? latencyMs;
  final int rxBytes;
  final int txBytes;
  final int? connectedAtMs;
  final bool tcpRetryRecommended;
  final bool symmetricNatHelpRecommended;

  static const empty = TunnelSnapshot();

  factory TunnelSnapshot.fromMap(Map<String, dynamic> map) {
    if (map.isEmpty) return empty;
    return TunnelSnapshot(
      rawState: '${map['state'] ?? 'idle'}',
      message: '${map['message'] ?? ''}',
      virtualIp: '${map['virtual_ip'] ?? ''}',
      peerVirtualIp: '${map['peer_virtual_ip'] ?? ''}',
      exposedLan: '${map['exposed_lan'] ?? ''}',
      network: '${map['network'] ?? ''}',
      latencyMs: (map['latency_ms'] as num?)?.toInt(),
      rxBytes: (map['rx_bytes'] as num?)?.toInt() ?? 0,
      txBytes: (map['tx_bytes'] as num?)?.toInt() ?? 0,
      connectedAtMs: (map['connected_at'] as num?)?.toInt(),
      tcpRetryRecommended: map['tcp_retry_recommended'] == true,
      symmetricNatHelpRecommended:
          map['symmetric_nat_help_recommended'] == true,
    );
  }

  TunnelPhase get phase => parseTunnelPhase(rawState);

  bool get isConnected => phase == TunnelPhase.connected;
  bool get isStopping => phase == TunnelPhase.stopping;
  bool get isDegraded => phase == TunnelPhase.degraded;
  bool get isWaitingApproval => phase == TunnelPhase.waitingApproval;
  bool get isFailed => phase == TunnelPhase.failed;

  /// 是否处于进行中或已连接的活跃态（可触发断开或取消）。
  bool get isActive => const {
        TunnelPhase.requestingVpn,
        TunnelPhase.preparing,
        TunnelPhase.exchanging,
        TunnelPhase.punching,
        TunnelPhase.configuring,
        TunnelPhase.connecting,
        TunnelPhase.handshaking,
        TunnelPhase.waitingApproval,
        TunnelPhase.connected,
        TunnelPhase.degraded,
        TunnelPhase.stopping,
      }.contains(phase);

  /// 解析共享网段列表。
  List<String> get exposedLanList => exposedLan
      .split(',')
      .map((item) => item.trim())
      .where((item) => item.isNotEmpty)
      .toList();
}

/// 测速状态与结果。
class SpeedTestResult {
  const SpeedTestResult({
    this.running = false,
    this.success,
    this.latencyMs,
    this.downloadMbps,
    this.uploadMbps,
    this.message = '',
  });

  final bool running;
  final bool? success;
  final double? latencyMs;
  final double? downloadMbps;
  final double? uploadMbps;
  final String message;

  static const idle = SpeedTestResult();

  bool get hasResult => running || success != null;

  factory SpeedTestResult.fromMap(Map<String, dynamic> map) {
    if (map.isEmpty) return idle;
    return SpeedTestResult(
      running: map['running'] == true,
      success: map['speed_success'] is bool ? map['speed_success'] as bool : null,
      latencyMs: (map['speed_latency_ms'] as num?)?.toDouble(),
      downloadMbps: (map['speed_download_mbps'] as num?)?.toDouble(),
      uploadMbps: (map['speed_upload_mbps'] as num?)?.toDouble(),
      message: '${map['message'] ?? ''}',
    );
  }
}

/// 格式化流量字节数。
String formatByteSize(num? input) {
  final value = (input ?? 0).toDouble();
  if (value < 1024) return '${value.toInt()} B';
  if (value < 1024 * 1024) return '${(value / 1024).toStringAsFixed(1)} KB';
  if (value < 1024 * 1024 * 1024) {
    return '${(value / (1024 * 1024)).toStringAsFixed(2)} MB';
  }
  return '${(value / (1024 * 1024 * 1024)).toStringAsFixed(2)} GB';
}

/// 格式化隧道持续时间（HH:mm:ss 或 mm:ss）。
String formatDuration(Duration duration) {
  final totalSeconds = duration.inSeconds < 0 ? 0 : duration.inSeconds;
  final hours = totalSeconds ~/ 3600;
  final minutes = (totalSeconds % 3600) ~/ 60;
  final seconds = totalSeconds % 60;
  final mm = minutes.toString().padLeft(2, '0');
  final ss = seconds.toString().padLeft(2, '0');
  if (hours > 0) {
    final hh = hours.toString().padLeft(2, '0');
    return '$hh:$mm:$ss';
  }
  return '$mm:$ss';
}
