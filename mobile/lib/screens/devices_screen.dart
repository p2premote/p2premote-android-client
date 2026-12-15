import 'package:flutter/material.dart';

import '../core/i18n/app_strings.dart';
import '../core/models/device.dart';
import '../core/state/mobile_controller.dart';
import '../core/theme/app_theme.dart';
import '../widgets/platform_icon.dart';
import '../widgets/status_badge.dart';
import '../widgets/surface_card.dart';

/// 设备列表页面：支持下拉刷新、关键词搜索、在线筛选、详情查看与远程唤醒。
class DevicesScreen extends StatefulWidget {
  const DevicesScreen({super.key, required this.controller});

  final MobileController controller;

  @override
  State<DevicesScreen> createState() => _DevicesScreenState();
}

class _DevicesScreenState extends State<DevicesScreen> {
  final _searchController = TextEditingController();
  String _query = '';
  bool _onlineOnly = false;

  @override
  void dispose() {
    _searchController.dispose();
    super.dispose();
  }

  List<DeviceItem> _filterDevices(List<DeviceItem> source) {
    final keyword = _query.trim().toLowerCase();
    return source.where((device) {
      if (_onlineOnly && !device.isOnline) return false;
      if (keyword.isEmpty) return true;
      final haystack = [
        device.name,
        device.alias,
        device.systemVersion,
        DeviceItem.platformLabel(device.platform),
      ].join(' ').toLowerCase();
      return haystack.contains(keyword);
    }).toList();
  }

  @override
  Widget build(BuildContext context) {
    final strings = AppStrings.of(context);
    final semantic = context.colors;
    final controller = widget.controller;
    final allDevices = controller.sortedDevices;
    final visibleDevices = _filterDevices(allDevices);

    return RefreshIndicator(
      onRefresh: () => controller.runAction(controller.refresh),
      child: ListView(
        physics: const AlwaysScrollableScrollPhysics(),
        padding: const EdgeInsets.fromLTRB(16, 8, 16, 24),
        children: [
          // 顶部状态汇总与同步状态
          Row(
            children: [
              Expanded(
                child: Text(
                  strings.deviceSummary(
                    allDevices.length,
                    controller.onlineDeviceCount,
                  ),
                  style: TextStyle(
                    fontSize: 13,
                    fontWeight: FontWeight.w600,
                    color: semantic.textSecondary,
                  ),
                ),
              ),
              StatusBadge(
                label: controller.status.isPresenceConnected
                    ? strings.presenceSynced
                    : strings.presenceSyncing,
                foreground: controller.status.isPresenceConnected
                    ? semantic.success
                    : semantic.warning,
                background: controller.status.isPresenceConnected
                    ? semantic.successSoft
                    : semantic.warningSoft,
              ),
            ],
          ),
          const SizedBox(height: 12),
          // 搜索与筛选栏（保留已激活的过滤条件入口，避免设备减少后无法清除）
          if (allDevices.length > 2 || _query.isNotEmpty || _onlineOnly) ...[
            Row(
              children: [
                Expanded(
                  child: TextField(
                    controller: _searchController,
                    onChanged: (value) => setState(() => _query = value),
                    decoration: InputDecoration(
                      hintText: strings.searchDevicesHint,
                      prefixIcon: const Icon(Icons.search_rounded, size: 20),
                      suffixIcon: _query.isNotEmpty
                          ? IconButton(
                              onPressed: () {
                                _searchController.clear();
                                setState(() => _query = '');
                              },
                              icon: const Icon(Icons.close_rounded, size: 18),
                            )
                          : null,
                      isDense: true,
                      contentPadding: const EdgeInsets.symmetric(
                        horizontal: 12,
                        vertical: 10,
                      ),
                    ),
                  ),
                ),
                const SizedBox(width: 8),
                FilterChip(
                  selected: _onlineOnly,
                  label: Text(strings.onlineOnly),
                  onSelected: (value) => setState(() => _onlineOnly = value),
                ),
              ],
            ),
            const SizedBox(height: 12),
          ],
          if (visibleDevices.isEmpty)
            SurfaceCard(
              padding: const EdgeInsets.symmetric(vertical: 36, horizontal: 20),
              child: Column(
                children: [
                  Icon(Icons.devices_other_rounded,
                      size: 40, color: semantic.textMuted),
                  const SizedBox(height: 10),
                  Text(
                    allDevices.isEmpty
                        ? strings.noDevices
                        : strings.noMatchingDevices,
                    style: TextStyle(
                      fontSize: 14,
                      color: semantic.textSecondary,
                    ),
                  ),
                ],
              ),
            )
          else
            for (final device in visibleDevices)
              _buildDeviceCard(context, strings, semantic, device),
        ],
      ),
    );
  }

  Widget _buildDeviceCard(
    BuildContext context,
    AppStrings strings,
    MobileSemanticColors semantic,
    DeviceItem device,
  ) {
    final controller = widget.controller;
    final isSelf = device.id == controller.status.deviceId;
    final isSelected = device.id == controller.selectedDeviceId;
    final selectable =
        !isSelf && !device.isMobile && !controller.tunnel.isActive && !controller.busy;

    return SurfaceCard(
      padding: const EdgeInsets.fromLTRB(14, 14, 14, 10),
      borderColor: isSelected ? semantic.brand : null,
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          InkWell(
            borderRadius: BorderRadius.circular(12),
            onTap: selectable
                ? () => controller.selectTargetDevice(device)
                : null,
            child: Row(
              children: [
                PlatformIconBadge(
                  platform: device.platform,
                  size: 44,
                  dimmed: !device.isOnline,
                ),
                const SizedBox(width: 12),
                Expanded(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Row(
                        children: [
                          Flexible(
                            child: Text(
                              device.displayName(strings.unnamedDevice),
                              maxLines: 1,
                              overflow: TextOverflow.ellipsis,
                              style: TextStyle(
                                fontSize: 15.5,
                                fontWeight: FontWeight.w700,
                                color: semantic.textPrimary,
                              ),
                            ),
                          ),
                          if (isSelf) ...[
                            const SizedBox(width: 6),
                            StatusBadge(
                              label: strings.thisDevice,
                              foreground: semantic.brand,
                              background: semantic.brandSoft,
                              showDot: false,
                            ),
                          ],
                        ],
                      ),
                      const SizedBox(height: 4),
                      Row(
                        children: [
                          StatusBadge(
                            label: device.isOnline
                                ? strings.online
                                : strings.offline,
                            foreground: device.isOnline
                                ? semantic.success
                                : semantic.textMuted,
                            background: device.isOnline
                                ? semantic.successSoft
                                : semantic.surfaceSubtle,
                          ),
                          const SizedBox(width: 8),
                          Expanded(
                            child: Text(
                              DeviceItem.platformLabel(device.platform),
                              maxLines: 1,
                              overflow: TextOverflow.ellipsis,
                              style: TextStyle(
                                fontSize: 12.5,
                                color: semantic.textSecondary,
                              ),
                            ),
                          ),
                        ],
                      ),
                    ],
                  ),
                ),
                if (isSelected)
                  Icon(Icons.check_circle_rounded,
                      color: semantic.brand, size: 22),
              ],
            ),
          ),
          if (device.isMobile && !isSelf) ...[
            const SizedBox(height: 8),
            Text(
              strings.mobileInitiatorOnly,
              style: TextStyle(fontSize: 12, color: semantic.textMuted),
            ),
          ],
          const SizedBox(height: 8),
          const Divider(),
          Row(
            children: [
              TextButton.icon(
                onPressed: () =>
                    _showDeviceDetailsSheet(context, strings, semantic, device),
                icon: const Icon(Icons.info_outline_rounded, size: 17),
                label: Text(strings.deviceDetails),
              ),
              if (!device.isOnline && device.wakeAvailable)
                TextButton.icon(
                  onPressed: controller.busy
                      ? null
                      : () async {
                          final res = await controller.wakeDevice(device);
                          if (res == 'sent' && context.mounted) {
                            ScaffoldMessenger.of(context).showSnackBar(
                              SnackBar(content: Text(strings.wakeSent)),
                            );
                          }
                        },
                  icon: const Icon(Icons.power_settings_new_rounded, size: 17),
                  label: Text(strings.wakeDevice),
                ),
            ],
          ),
        ],
      ),
    );
  }

  void _showDeviceDetailsSheet(
    BuildContext context,
    AppStrings strings,
    MobileSemanticColors semantic,
    DeviceItem device,
  ) {
    showModalBottomSheet<void>(
      context: context,
      isScrollControlled: true,
      builder: (ctx) => SafeArea(
        child: Padding(
          padding: const EdgeInsets.fromLTRB(20, 12, 20, 24),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              Center(
                child: Container(
                  width: 36,
                  height: 4,
                  decoration: BoxDecoration(
                    color: semantic.border,
                    borderRadius: BorderRadius.circular(999),
                  ),
                ),
              ),
              const SizedBox(height: 16),
              Row(
                children: [
                  PlatformIconBadge(platform: device.platform, size: 46),
                  const SizedBox(width: 12),
                  Expanded(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Text(
                          device.displayName(strings.unnamedDevice),
                          style: TextStyle(
                            fontSize: 18,
                            fontWeight: FontWeight.w700,
                            color: semantic.textPrimary,
                          ),
                        ),
                        const SizedBox(height: 2),
                        Text(
                          DeviceItem.platformLabel(device.platform),
                          style: TextStyle(
                            fontSize: 13,
                            color: semantic.textSecondary,
                          ),
                        ),
                      ],
                    ),
                  ),
                ],
              ),
              const SizedBox(height: 16),
              const Divider(),
              const SizedBox(height: 8),
              _detailRow(semantic, strings.systemVersion, device.systemVersion),
              _detailRow(semantic, strings.clientVersion, device.clientVersion),
              _detailRow(semantic, strings.publicIp, device.publicIp),
              if (device.remoteAccess.enabled)
                _detailRow(
                  semantic,
                  strings.remoteAccess,
                  '${device.remoteAccess.protocol.toUpperCase()} :${device.remoteAccess.port}',
                ),
              CopyableInfoRow(
                label: strings.deviceUuid,
                value: device.uuid,
                icon: Icons.fingerprint_rounded,
              ),
            ],
          ),
        ),
      ),
    );
  }

  Widget _detailRow(
    MobileSemanticColors semantic,
    String label,
    String value,
  ) {
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 7, horizontal: 4),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          SizedBox(
            width: 100,
            child: Text(
              label,
              style: TextStyle(fontSize: 13, color: semantic.textSecondary),
            ),
          ),
          Expanded(
            child: Text(
              value.isEmpty ? '—' : value,
              style: TextStyle(
                fontSize: 13.5,
                fontWeight: FontWeight.w600,
                color: semantic.textPrimary,
              ),
            ),
          ),
        ],
      ),
    );
  }
}
