import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';

import '../core/i18n/app_strings.dart';
import '../core/models/app_status.dart';
import '../core/services/mobile_bridge.dart';
import '../core/theme/app_theme.dart';
import '../widgets/surface_card.dart';

import 'login_sessions.dart';

/// 登录设备管理与连接偏好设置。
class ConnectionSettingsScreen extends StatefulWidget {
  const ConnectionSettingsScreen({super.key, required this.bridge});

  final MobileBridge bridge;

  @override
  State<ConnectionSettingsScreen> createState() =>
      _ConnectionSettingsScreenState();
}

class _ConnectionSettingsScreenState extends State<ConnectionSettingsScreen> {
  bool? _preferIpv6;
  bool? _preferTcp;
  bool _saving = false;
  String? _error;

  @override
  void initState() {
    super.initState();
    _loadPreferences();
  }

  Future<void> _loadPreferences() async {
    try {
      final prefs = await widget.bridge.fetchConnectionPreferences();
      if (!mounted) return;
      setState(() {
        _preferIpv6 = prefs.preferIpv6;
        _preferTcp = prefs.preferTcp;
      });
    } catch (err) {
      if (!mounted) return;
      setState(() => _error = '$err'.replaceFirst('Exception: ', ''));
    }
  }

  Future<void> _savePreferences(bool nextIpv6, bool nextTcp) async {
    setState(() {
      _saving = true;
      _error = null;
    });
    try {
      await widget.bridge.saveConnectionPreferences(
        ConnectionPreferences(preferIpv6: nextIpv6, preferTcp: nextTcp),
      );
      if (!mounted) return;
      setState(() {
        _preferIpv6 = nextIpv6;
        _preferTcp = nextTcp;
      });
    } catch (err) {
      if (!mounted) return;
      setState(() => _error = '$err'.replaceFirst('Exception: ', ''));
    } finally {
      if (mounted) setState(() => _saving = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final strings = AppStrings.of(context);
    final semantic = context.colors;
    final loaded = _preferIpv6 != null && _preferTcp != null;

    final android = defaultTargetPlatform == TargetPlatform.android;
    return Scaffold(
      appBar: AppBar(title: Text(android ? strings.settingsTitle : strings.connectionSettings)),
      body: ListView(
        padding: const EdgeInsets.all(16),
        children: [
          if (android) ...[
            SurfaceCard(
              padding: const EdgeInsets.symmetric(vertical: 4),
              child: ListTile(
                leading: Icon(Icons.devices_rounded, color: semantic.brand),
                title: Text(strings.sessionsTitle),
                trailing: const Icon(Icons.chevron_right_rounded),
                onTap: () => Navigator.push<void>(
                  context,
                  MaterialPageRoute(
                    builder: (_) => LoginSessions(bridge: widget.bridge),
                  ),
                ),
              ),
            ),
            const SizedBox(height: 20),
            Text(strings.connectionSettings, style: Theme.of(context).textTheme.titleSmall),
            const SizedBox(height: 8),
          ],
          if (!loaded || _saving)
            const Padding(
              padding: EdgeInsets.only(bottom: 12),
              child: LinearProgressIndicator(),
            ),
          if (_error != null)
            Container(
              margin: const EdgeInsets.only(bottom: 12),
              padding: const EdgeInsets.all(12),
              decoration: BoxDecoration(
                color: semantic.dangerSoft,
                borderRadius: BorderRadius.circular(12),
              ),
              child: Text(
                _error!,
                style: TextStyle(color: semantic.danger, fontSize: 13),
              ),
            ),
          SurfaceCard(
            padding: const EdgeInsets.symmetric(vertical: 4),
            child: Column(
              children: [
                SwitchListTile(
                  title: Text(
                    strings.preferIpv6,
                    style: const TextStyle(fontWeight: FontWeight.w600),
                  ),
                  subtitle: Text(
                    strings.preferIpv6Sub,
                    style: TextStyle(fontSize: 13, color: semantic.textSecondary),
                  ),
                  value: _preferIpv6 ?? false,
                  onChanged: !loaded || _saving
                      ? null
                      : (value) => _savePreferences(value, _preferTcp!),
                ),
                const Divider(indent: 16, endIndent: 16),
                SwitchListTile(
                  title: Text(
                    strings.preferTcp,
                    style: const TextStyle(fontWeight: FontWeight.w600),
                  ),
                  subtitle: Text(
                    strings.preferTcpSub,
                    style: TextStyle(fontSize: 13, color: semantic.textSecondary),
                  ),
                  value: _preferTcp ?? false,
                  onChanged: !loaded || _saving
                      ? null
                      : (value) => _savePreferences(_preferIpv6!, value),
                ),
              ],
            ),
          ),
          Padding(
            padding: const EdgeInsets.symmetric(horizontal: 6),
            child: Text(
              strings.settingsAutoSaveHint,
              style: TextStyle(fontSize: 12.5, color: semantic.textSecondary),
            ),
          ),
        ],
      ),
    );
  }
}
