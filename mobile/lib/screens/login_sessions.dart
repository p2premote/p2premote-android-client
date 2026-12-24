import 'package:flutter/material.dart';
import '../core/models/device.dart';
import '../core/services/mobile_bridge.dart';
import '../core/i18n/app_strings.dart';
import '../widgets/platform_icon.dart';

class LoginSessions extends StatefulWidget {
  const LoginSessions({super.key, required this.bridge});
  final MobileBridge bridge;
  @override
  State<LoginSessions> createState() => _LoginSessionsState();
}

class _LoginSessionsState extends State<LoginSessions> {
  List<Map> rows = [];
  bool busy = true;
  bool failed = false;

  @override
  void initState() {
    super.initState();
    load();
  }

  Future<void> load([String? id]) async {
    setState(() {
      busy = true;
      failed = false;
    });
    try {
      if (id != null) {
        await widget.bridge.revokeSession(id);
      }
      final result = await widget.bridge.loginSessions();
      rows = result.cast<Map>();
    } catch (_) {
      failed = true;
      rows = [];
    } finally {
      if (mounted) setState(() => busy = false);
    }
  }

  String name(Map row) {
    final s = AppStrings.of(context);
    final label = (row['name'] ?? '').toString().trim();
    return label.isEmpty ? s.sessionsUnknown : label;
  }

  String time(Map row) {
    final date = DateTime.tryParse(row['created_at'].toString())?.toLocal();
    return date == null ? '—' : date.toString().substring(0, 19);
  }

  String meta(Map row) {
    final parts = <String>[];
    final sys = (row['system_version'] ?? '').toString().trim();
    final ip = (row['lan_ip'] ?? '').toString().trim();
    if (sys.isNotEmpty) parts.add(sys);
    if (ip.isNotEmpty) parts.add(ip);
    return parts.join(' · ');
  }

  Future<void> confirm([Map? row]) async {
    final s = AppStrings.of(context);
    final accepted = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        title: Text(row == null ? s.sessionsOther : name(row)),
        content: Text(
            row == null ? s.sessionsAll : '${time(row)}\n${s.sessionsOne}'),
        actions: [
          TextButton(
              onPressed: () => Navigator.pop(context, false),
              child: Text(s.cancel)),
          FilledButton(
              style: FilledButton.styleFrom(
                  backgroundColor: Theme.of(context).colorScheme.error),
              onPressed: () => Navigator.pop(context, true),
              child: Text(s.logoutAction)),
        ],
      ),
    );
    if (mounted && accepted == true) {
      await load(row == null ? 'others' : row['id'] as String);
    }
  }

  @override
  Widget build(BuildContext context) {
    final s = AppStrings.of(context);
    final colors = Theme.of(context).colorScheme;
    final refresh = IconButton(
        tooltip: s.refresh,
        onPressed: busy ? null : () => load(),
        icon: const Icon(Icons.refresh));
    final content = Column(children: [
      if (busy) const LinearProgressIndicator(),
      Expanded(
          child: failed
              ? Center(
                  child: Column(mainAxisSize: MainAxisSize.min, children: [
                  Text(s.sessionsFail),
                  TextButton(onPressed: () => load(), child: Text(s.retry))
                ]))
              : ListView.separated(
                  itemCount: rows.length,
                  separatorBuilder: (_, index) =>
                      const Divider(height: 1, indent: 16, endIndent: 16),
                  itemBuilder: (context, index) {
                    final row = rows[index];
                    final current = row['current'] == true;
                    final info = meta(row);
                    final type = (row['device_type'] ?? '').toString();
                    final sys = (row['system_version'] ?? '').toString();
                    final hasPlatform =
                        type.trim().isNotEmpty || sys.trim().isNotEmpty;
                    return ListTile(
                      leading: hasPlatform
                          ? PlatformIconBadge(
                              platform: DeviceItem.detectPlatform(type, sys),
                              size: 26,
                              plain: true,
                              online: true,
                            )
                          : null,
                      title: Text(name(row),
                          maxLines: 2, overflow: TextOverflow.ellipsis),
                      subtitle: Text(
                        info.isEmpty
                            ? '${s.sessionsTime}\n${time(row)}'
                            : '$info\n${s.sessionsTime} · ${time(row)}',
                        maxLines: 2,
                        overflow: TextOverflow.ellipsis,
                      ),
                      isThreeLine: true,
                      trailing: current
                          ? Text(s.sessionsHere,
                              style: TextStyle(
                                  color: colors.primary,
                                  fontWeight: FontWeight.w600))
                          : TextButton(
                              onPressed: busy ? null : () => confirm(row),
                              child: Text(s.logoutAction)),
                    );
                  })),
      const Divider(height: 1),
      Padding(
          padding: const EdgeInsets.all(16),
          child: OutlinedButton.icon(
              style: OutlinedButton.styleFrom(foregroundColor: colors.error),
              onPressed: busy || !rows.any((r) => r['current'] == false)
                  ? null
                  : () => confirm(),
              icon: const Icon(Icons.logout, size: 18),
              label: Text(s.sessionsOther))),
    ]);
    return Scaffold(
        appBar: AppBar(title: Text(s.sessionsTitle), actions: [refresh]),
        body: SafeArea(child: content));
  }
}
