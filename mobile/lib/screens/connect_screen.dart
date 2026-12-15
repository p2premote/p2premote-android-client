import 'dart:async';
import 'package:flutter/material.dart';

import '../core/i18n/app_strings.dart';
import '../core/models/device.dart';
import '../core/models/tunnel_state.dart';
import '../core/state/mobile_controller.dart';
import '../core/theme/app_theme.dart';
import '../widgets/platform_icon.dart';
import '../widgets/status_badge.dart';
import '../widgets/surface_card.dart';
import 'connection_settings_screen.dart';

/// 手机端连接主页面：目标设备、隧道状态、网络指标、虚拟 IP 复制与测速。
class ConnectScreen extends StatefulWidget {
  const ConnectScreen({super.key, required this.controller});

  final MobileController controller;

  @override
  State<ConnectScreen> createState() => _ConnectScreenState();
}

class _ConnectScreenState extends State<ConnectScreen> {
  Timer? _durationTimer;

  @override
  void initState() {
    super.initState();
    widget.controller.addListener(_syncTimer);
    _syncTimer();
  }

  @override
  void didUpdateWidget(covariant ConnectScreen oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.controller != widget.controller) {
      oldWidget.controller.removeListener(_syncTimer);
      widget.controller.addListener(_syncTimer);
      _syncTimer();
    }
  }

  void _syncTimer() {
    final tunnel = widget.controller.tunnel;
    final shouldTick = tunnel.isConnected && (tunnel.connectedAtMs ?? 0) > 0;
    if (shouldTick && _durationTimer == null) {
      _durationTimer = Timer.periodic(const Duration(seconds: 1), (_) {
        if (mounted) setState(() {});
      });
    } else if (!shouldTick && _durationTimer != null) {
      _durationTimer?.cancel();
      _durationTimer = null;
    }
  }

  @override
  void dispose() {
    widget.controller.removeListener(_syncTimer);
    _durationTimer?.cancel();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final strings = AppStrings.of(context);
    final semantic = context.colors;
    final controller = widget.controller;
    final target = controller.selectedDevice;
    final tunnel = controller.tunnel;
    final speed = controller.speed;
    final status = controller.status;

    final canConnect = !controller.busy &&
        !tunnel.isStopping &&
        status.vpnSupported &&
        (tunnel.isActive || (target != null && target.isOnline));

    return ListView(
      padding: const EdgeInsets.fromLTRB(16, 8, 16, 24),
      children: [
        _buildTargetCard(context, strings, semantic, target, tunnel),
        _buildTunnelStatusCard(
          context,
          strings,
          semantic,
          target,
          tunnel,
          canConnect,
        ),
        if (tunnel.isConnected)
          _buildSpeedTestCard(context, strings, semantic, speed),
        if (!tunnel.isConnected &&
            (tunnel.tcpRetryRecommended ||
                tunnel.symmetricNatHelpRecommended))
          _buildNetworkAdviceCard(context, strings, semantic, tunnel),
        if (!status.vpnSupported)
          SurfaceCard(
            borderColor: semantic.warning.withOpacity(0.5),
            child: Row(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Icon(Icons.info_outline_rounded,
                    color: semantic.warning, size: 20),
                const SizedBox(width: 10),
                Expanded(
                  child: Text(
                    strings.iosSimulatorUnsupported,
                    style: TextStyle(
                      fontSize: 13,
                      height: 1.45,
                      color: semantic.textSecondary,
                    ),
                  ),
                ),
              ],
            ),
          ),
        Padding(
          padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 4),
          child: Text(
            strings.usageFooterHint,
            style: TextStyle(
              fontSize: 12.5,
              height: 1.45,
              color: semantic.textMuted,
            ),
          ),
        ),
      ],
    );
  }

  Widget _buildTargetCard(
    BuildContext context,
    AppStrings strings,
    MobileSemanticColors semantic,
    DeviceItem? target,
    TunnelSnapshot tunnel,
  ) {
    return SurfaceCard(
      padding: const EdgeInsets.all(14),
      child: InkWell(
        borderRadius: BorderRadius.circular(12),
        onTap: () => widget.controller.setTab(1),
        child: Padding(
          padding: const EdgeInsets.all(2),
          child: Row(
            children: [
              PlatformIconBadge(
                platform: target?.platform ?? DevicePlatformKind.unknown,
                size: 44,
                dimmed: target != null && !target.isOnline,
              ),
              const SizedBox(width: 12),
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      strings.targetDevice,
                      style: TextStyle(
                        fontSize: 12,
                        color: semantic.textSecondary,
                      ),
                    ),
                    const SizedBox(height: 2),
                    Text(
                      target == null
                          ? strings.selectDeviceTitle
                          : target.displayName(strings.unnamedDevice),
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: TextStyle(
                        fontSize: 16,
                        fontWeight: FontWeight.w700,
                        color: semantic.textPrimary,
                      ),
                    ),
                    const SizedBox(height: 2),
                    Text(
                      target == null
                          ? strings.selectDeviceHint
                          : '${DeviceItem.platformLabel(target.platform)} · ${target.isOnline ? strings.online : strings.offline}',
                      style: TextStyle(
                        fontSize: 12.5,
                        color: target != null && target.isOnline
                            ? semantic.success
                            : semantic.textSecondary,
                      ),
                    ),
                  ],
                ),
              ),
              const SizedBox(width: 8),
              Row(
                mainAxisSize: MainAxisSize.min,
                children: [
                  if (!tunnel.isActive && target != null)
                    Text(
                      strings.changeTarget,
                      style: TextStyle(
                        fontSize: 13,
                        fontWeight: FontWeight.w600,
                        color: semantic.brand,
                      ),
                    ),
                  Icon(
                    Icons.chevron_right_rounded,
                    color: semantic.textSecondary,
                  ),
                ],
              ),
            ],
          ),
        ),
      ),
    );
  }

  Widget _buildTunnelStatusCard(
    BuildContext context,
    AppStrings strings,
    MobileSemanticColors semantic,
    DeviceItem? target,
    TunnelSnapshot tunnel,
    bool canConnect,
  ) {
    final badge = _resolveBadge(strings, semantic, tunnel);
    final durationText = _resolveDurationText(tunnel);
    final remote = target?.remoteAccess;

    return SurfaceCard(
      borderColor: tunnel.isConnected
          ? semantic.success.withOpacity(0.45)
          : tunnel.isFailed
              ? semantic.danger.withOpacity(0.45)
              : null,
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Row(
            children: [
              Container(
                width: 44,
                height: 44,
                decoration: BoxDecoration(
                  color: badge.background,
                  borderRadius: BorderRadius.circular(12),
                ),
                child: Icon(badge.icon, color: badge.foreground, size: 24),
              ),
              const SizedBox(width: 12),
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      badge.title,
                      style: TextStyle(
                        fontSize: 18,
                        fontWeight: FontWeight.w700,
                        color: semantic.textPrimary,
                      ),
                    ),
                    if (tunnel.message.isNotEmpty) ...[
                      const SizedBox(height: 2),
                      Text(
                        tunnel.message,
                        style: TextStyle(
                          fontSize: 13,
                          color: semantic.textSecondary,
                        ),
                      ),
                    ],
                  ],
                ),
              ),
              StatusBadge(
                label: badge.shortLabel,
                foreground: badge.foreground,
                background: badge.background,
              ),
            ],
          ),
          if (tunnel.isActive && !tunnel.isConnected) ...[
            const SizedBox(height: 14),
            ClipRRect(
              borderRadius: BorderRadius.circular(999),
              child: LinearProgressIndicator(
                minHeight: 4,
                color: badge.foreground,
                backgroundColor: badge.background,
              ),
            ),
          ],
          if (tunnel.isConnected) ...[
            const SizedBox(height: 16),
            const Divider(),
            const SizedBox(height: 10),
            CopyableInfoRow(
              label: strings.peerVirtualIp,
              value: tunnel.peerVirtualIp,
              icon: Icons.lan_outlined,
            ),
            if (tunnel.virtualIp.isNotEmpty)
              CopyableInfoRow(
                label: strings.localVirtualIp,
                value: tunnel.virtualIp,
                icon: Icons.smartphone_rounded,
              ),
            if (remote != null && remote.enabled && tunnel.peerVirtualIp.isNotEmpty)
              CopyableInfoRow(
                label: remote.isVnc ? strings.vncAddress : strings.rdpAddress,
                value: '${tunnel.peerVirtualIp}:${remote.port}',
                icon: Icons.desktop_windows_outlined,
              ),
            if (tunnel.exposedLanList.isNotEmpty) ...[
              const SizedBox(height: 8),
              Text(
                strings.exposedLan,
                style: TextStyle(fontSize: 12, color: semantic.textSecondary),
              ),
              const SizedBox(height: 6),
              Wrap(
                spacing: 6,
                runSpacing: 6,
                children: [
                  for (final cidr in tunnel.exposedLanList)
                    Container(
                      padding: const EdgeInsets.symmetric(
                          horizontal: 10, vertical: 5),
                      decoration: BoxDecoration(
                        color: semantic.surfaceSubtle,
                        borderRadius: BorderRadius.circular(8),
                      ),
                      child: Text(
                        cidr,
                        style: TextStyle(
                          fontSize: 12,
                          fontFamily: 'monospace',
                          fontWeight: FontWeight.w600,
                          color: semantic.textPrimary,
                        ),
                      ),
                    ),
                ],
              ),
            ],
            const SizedBox(height: 14),
            Row(
              children: [
                Expanded(
                  child: MetricTile(
                    label: strings.latency,
                    value: tunnel.latencyMs != null
                        ? '${tunnel.latencyMs} ms'
                        : '—',
                    icon: Icons.speed_rounded,
                    accentColor: _latencyColor(semantic, tunnel.latencyMs),
                  ),
                ),
                const SizedBox(width: 10),
                Expanded(
                  child: MetricTile(
                    label: strings.protocol,
                    value: tunnel.network.isEmpty
                        ? '—'
                        : tunnel.network.toUpperCase(),
                    icon: Icons.swap_horiz_rounded,
                  ),
                ),
              ],
            ),
            const SizedBox(height: 10),
            Row(
              children: [
                Expanded(
                  child: MetricTile(
                    label: strings.downloadTraffic,
                    value: formatByteSize(tunnel.rxBytes),
                    icon: Icons.arrow_downward_rounded,
                  ),
                ),
                const SizedBox(width: 10),
                Expanded(
                  child: MetricTile(
                    label: strings.uploadTraffic,
                    value: formatByteSize(tunnel.txBytes),
                    icon: Icons.arrow_upward_rounded,
                  ),
                ),
              ],
            ),
            if (durationText != null) ...[
              const SizedBox(height: 10),
              MetricTile(
                label: strings.duration,
                value: durationText,
                icon: Icons.schedule_rounded,
              ),
            ],
          ],
          const SizedBox(height: 18),
          FilledButton.icon(
            style: tunnel.isActive
                ? FilledButton.styleFrom(
                    backgroundColor: semantic.danger,
                    foregroundColor: Colors.white,
                  )
                : null,
            onPressed: canConnect
                ? () => widget.controller.toggleTunnel(strings.unnamedDevice)
                : null,
            icon: Icon(
              tunnel.isActive ? Icons.link_off_rounded : Icons.link_rounded,
            ),
            label: Text(_resolveButtonLabel(strings, tunnel)),
          ),
        ],
      ),
    );
  }

  Widget _buildSpeedTestCard(
    BuildContext context,
    AppStrings strings,
    MobileSemanticColors semantic,
    SpeedTestResult speed,
  ) {
    return SurfaceCard(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Row(
            children: [
              Icon(Icons.network_check_rounded,
                  size: 20, color: semantic.brand),
              const SizedBox(width: 8),
              Expanded(
                child: Text(
                  strings.testSpeedAction,
                  style: TextStyle(
                    fontSize: 15,
                    fontWeight: FontWeight.w700,
                    color: semantic.textPrimary,
                  ),
                ),
              ),
              SizedBox(
                height: 36,
                child: OutlinedButton(
                  style: OutlinedButton.styleFrom(
                    minimumSize: const Size(88, 36),
                    padding: const EdgeInsets.symmetric(horizontal: 14),
                  ),
                  onPressed: widget.controller.busy || speed.running
                      ? null
                      : widget.controller.runSpeedTest,
                  child: Text(
                    speed.running
                        ? strings.testingSpeed
                        : strings.testSpeedAction,
                    style: const TextStyle(fontSize: 13),
                  ),
                ),
              ),
            ],
          ),
          if (speed.running) ...[
            const SizedBox(height: 12),
            const LinearProgressIndicator(),
          ] else if (speed.success == false) ...[
            const SizedBox(height: 10),
            Text(
              strings.speedFailed(speed.message),
              style: TextStyle(fontSize: 13, color: semantic.danger),
            ),
          ] else if (speed.success == true) ...[
            const SizedBox(height: 12),
            Row(
              children: [
                Expanded(
                  child: MetricTile(
                    label: strings.speedDownload,
                    value:
                        '${speed.downloadMbps?.toStringAsFixed(1) ?? '—'} Mbps',
                    icon: Icons.download_rounded,
                    accentColor: semantic.brand,
                  ),
                ),
                const SizedBox(width: 10),
                Expanded(
                  child: MetricTile(
                    label: strings.speedUpload,
                    value:
                        '${speed.uploadMbps?.toStringAsFixed(1) ?? '—'} Mbps',
                    icon: Icons.upload_rounded,
                    accentColor: semantic.success,
                  ),
                ),
              ],
            ),
          ],
        ],
      ),
    );
  }

  Widget _buildNetworkAdviceCard(
    BuildContext context,
    AppStrings strings,
    MobileSemanticColors semantic,
    TunnelSnapshot tunnel,
  ) {
    final advice = tunnel.tcpRetryRecommended
        ? strings.tcpRetryHint
        : strings.symmetricNatHint;

    return SurfaceCard(
      borderColor: semantic.info.withOpacity(0.45),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Icon(Icons.tips_and_updates_outlined,
                  color: semantic.info, size: 20),
              const SizedBox(width: 8),
              Expanded(
                child: Text(
                  advice,
                  style: TextStyle(
                    fontSize: 13,
                    height: 1.45,
                    color: semantic.textPrimary,
                  ),
                ),
              ),
            ],
          ),
          const SizedBox(height: 10),
          Align(
            alignment: Alignment.centerRight,
            child: TextButton(
              onPressed: () => Navigator.push<void>(
                context,
                MaterialPageRoute(
                  builder: (_) => ConnectionSettingsScreen(
                    bridge: widget.controller.bridge,
                  ),
                ),
              ),
              child: Text(strings.openSettings),
            ),
          ),
        ],
      ),
    );
  }

  String? _resolveDurationText(TunnelSnapshot tunnel) {
    final connectedAt = tunnel.connectedAtMs;
    if (!tunnel.isConnected || connectedAt == null || connectedAt <= 0) {
      return null;
    }
    final elapsed = DateTime.now().difference(
      DateTime.fromMillisecondsSinceEpoch(connectedAt),
    );
    return formatDuration(elapsed);
  }

  Color? _latencyColor(MobileSemanticColors semantic, int? latencyMs) {
    if (latencyMs == null) return null;
    if (latencyMs <= 60) return semantic.success;
    if (latencyMs <= 150) return semantic.warning;
    return semantic.danger;
  }

  String _resolveButtonLabel(AppStrings strings, TunnelSnapshot tunnel) {
    if (tunnel.isStopping) return strings.disconnectingAction;
    if (tunnel.isConnected) return strings.disconnectAction;
    if (tunnel.isActive) {
      return tunnel.isDegraded
          ? strings.cancelRecoveryAction
          : strings.cancelConnectAction;
    }
    return strings.connectAction;
  }

  _TunnelBadgeStyle _resolveBadge(
    AppStrings strings,
    MobileSemanticColors semantic,
    TunnelSnapshot tunnel,
  ) {
    if (tunnel.isConnected) {
      return _TunnelBadgeStyle(
        title: strings.statusConnected,
        shortLabel: strings.statusConnected,
        icon: Icons.verified_user_rounded,
        foreground: semantic.success,
        background: semantic.successSoft,
      );
    }
    if (tunnel.isStopping) {
      return _TunnelBadgeStyle(
        title: strings.statusStopping,
        shortLabel: strings.disconnectingAction,
        icon: Icons.power_settings_new_rounded,
        foreground: semantic.warning,
        background: semantic.warningSoft,
      );
    }
    if (tunnel.isWaitingApproval) {
      return _TunnelBadgeStyle(
        title: strings.statusWaitingApproval,
        shortLabel: strings.statusWaitingApproval,
        icon: Icons.hourglass_top_rounded,
        foreground: semantic.warning,
        background: semantic.warningSoft,
      );
    }
    if (tunnel.isDegraded) {
      return _TunnelBadgeStyle(
        title: strings.statusDegraded,
        shortLabel: strings.statusDegraded,
        icon: Icons.sync_problem_rounded,
        foreground: semantic.warning,
        background: semantic.warningSoft,
      );
    }
    if (tunnel.isActive) {
      return _TunnelBadgeStyle(
        title: strings.statusConnecting,
        shortLabel: strings.statusConnecting,
        icon: Icons.radar_rounded,
        foreground: semantic.brand,
        background: semantic.brandSoft,
      );
    }
    if (tunnel.isFailed) {
      return _TunnelBadgeStyle(
        title: strings.statusFailed,
        shortLabel: strings.statusFailed,
        icon: Icons.error_outline_rounded,
        foreground: semantic.danger,
        background: semantic.dangerSoft,
      );
    }
    return _TunnelBadgeStyle(
      title: strings.statusIdle,
      shortLabel: strings.statusIdle,
      icon: Icons.shield_outlined,
      foreground: semantic.textSecondary,
      background: semantic.surfaceSubtle,
    );
  }
}

class _TunnelBadgeStyle {
  const _TunnelBadgeStyle({
    required this.title,
    required this.shortLabel,
    required this.icon,
    required this.foreground,
    required this.background,
  });

  final String title;
  final String shortLabel;
  final IconData icon;
  final Color foreground;
  final Color background;
}
