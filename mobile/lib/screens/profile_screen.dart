import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';

import '../core/i18n/app_strings.dart';
import '../core/models/app_status.dart';
import '../core/state/mobile_controller.dart';
import '../core/theme/app_theme.dart';
import '../widgets/status_badge.dart';
import '../widgets/surface_card.dart';
import 'connection_settings_screen.dart';

/// 个人中心页面：账号与会员信息、本机别名、外观与语言偏好、连接设置、诊断日志与退出登录。
class ProfileScreen extends StatelessWidget {
  const ProfileScreen({super.key, required this.controller});

  final MobileController controller;

  @override
  Widget build(BuildContext context) {
    final strings = AppStrings.of(context);
    final semantic = context.colors;
    final status = controller.status;
    final username = status.username.isEmpty ? '—' : status.username;
    final initial = username.isNotEmpty ? username.substring(0, 1).toUpperCase() : 'P';

    return ListView(
      padding: const EdgeInsets.fromLTRB(16, 8, 16, 28),
      children: [
        // 账号与会员卡片
        SurfaceCard(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Row(
                children: [
                  CircleAvatar(
                    radius: 24,
                    backgroundColor: semantic.brandSoft,
                    child: Text(
                      initial,
                      style: TextStyle(
                        fontSize: 18,
                        fontWeight: FontWeight.w800,
                        color: semantic.brand,
                      ),
                    ),
                  ),
                  const SizedBox(width: 12),
                  Expanded(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Text(
                          username,
                          style: TextStyle(
                            fontSize: 18,
                            fontWeight: FontWeight.w700,
                            color: semantic.textPrimary,
                          ),
                        ),
                        const SizedBox(height: 4),
                        _buildMemberBadge(strings, semantic),
                      ],
                    ),
                  ),
                ],
              ),
              if (status.memberExpireTime.isNotEmpty ||
                  status.trialExpireTime.isNotEmpty ||
                  (status.trialRemainingDays != null &&
                      status.trialRemainingDays! > 0)) ...[
                const SizedBox(height: 12),
                Container(
                  width: double.infinity,
                  padding:
                      const EdgeInsets.symmetric(horizontal: 12, vertical: 8),
                  decoration: BoxDecoration(
                    color: semantic.surfaceSubtle,
                    borderRadius: BorderRadius.circular(10),
                  ),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      if (status.memberExpireTime.isNotEmpty)
                        Text(
                          '${strings.memberExpire}：${formatDateTimeLabel(status.memberExpireTime)}',
                          style: TextStyle(
                            fontSize: 12.5,
                            color: semantic.textSecondary,
                          ),
                        ),
                      if (status.trialExpireTime.isNotEmpty)
                        Text(
                          '${strings.trialExpire}：${formatDateTimeLabel(status.trialExpireTime)}',
                          style: TextStyle(
                            fontSize: 12.5,
                            color: semantic.textSecondary,
                          ),
                        ),
                      if (status.trialRemainingDays != null &&
                          status.trialRemainingDays! > 0 &&
                          !status.isPro)
                        Text(
                          strings.trialDaysLeft(status.trialRemainingDays!),
                          style: TextStyle(
                            fontSize: 12.5,
                            fontWeight: FontWeight.w600,
                            color: semantic.warning,
                          ),
                        ),
                    ],
                  ),
                ),
              ],
              const SizedBox(height: 10),
              const Divider(),
              const SizedBox(height: 4),
              CopyableInfoRow(
                label: strings.deviceUuid,
                value: status.deviceUuid,
                icon: Icons.fingerprint_rounded,
              ),
              Align(
                alignment: Alignment.centerLeft,
                child: TextButton.icon(
                  onPressed: controller.busy
                      ? null
                      : () => _showRenameDialog(context, strings),
                  icon: const Icon(Icons.edit_outlined, size: 17),
                  label: Text(strings.editDeviceAlias),
                ),
              ),
            ],
          ),
        ),

        // 偏好设置分组
        _sectionTitle(semantic, strings.sectionPreferences),
        SurfaceCard(
          padding: const EdgeInsets.symmetric(vertical: 4),
          child: Column(
            children: [
              if (!status.notificationGranted) ...[
                ListTile(
                  leading: Icon(Icons.notifications_active_outlined,
                      color: semantic.warning),
                  title: Text(strings.enableNotifications),
                  subtitle: Text(
                    strings.enableNotificationsSub,
                    style:
                        TextStyle(fontSize: 12.5, color: semantic.textSecondary),
                  ),
                  trailing: const Icon(Icons.chevron_right_rounded),
                  onTap: () => controller.runAction(
                    controller.bridge.openNotificationSettings,
                  ),
                ),
                const Divider(indent: 16, endIndent: 16),
              ],
              ListTile(
                leading: Icon(Icons.tune_rounded, color: semantic.brand),
                title: Text(defaultTargetPlatform == TargetPlatform.android
                    ? strings.settingsTitle
                    : strings.connectionSettings),
                subtitle: Text(
                  defaultTargetPlatform == TargetPlatform.android
                      ? strings.settingsSubtitle
                      : strings.connectionSettingsSub,
                  style:
                      TextStyle(fontSize: 12.5, color: semantic.textSecondary),
                ),
                trailing: const Icon(Icons.chevron_right_rounded),
                onTap: () => Navigator.push<void>(
                  context,
                  MaterialPageRoute(
                    builder: (_) => ConnectionSettingsScreen(
                      bridge: controller.bridge,
                    ),
                  ),
                ),
              ),
              const Divider(indent: 16, endIndent: 16),
              ListTile(
                leading:
                    Icon(Icons.palette_outlined, color: semantic.textSecondary),
                title: Text(strings.appearance),
                trailing: Text(
                  _themeLabel(strings, controller.themeMode),
                  style: TextStyle(
                    fontSize: 13,
                    color: semantic.textSecondary,
                  ),
                ),
                onTap: () => _showThemePicker(context, strings),
              ),
              const Divider(indent: 16, endIndent: 16),
              ListTile(
                leading: Icon(Icons.language_rounded,
                    color: semantic.textSecondary),
                title: Text(strings.language),
                trailing: Text(
                  _languageLabel(strings, controller.language),
                  style: TextStyle(
                    fontSize: 13,
                    color: semantic.textSecondary,
                  ),
                ),
                onTap: () => _showLanguagePicker(context, strings),
              ),
            ],
          ),
        ),

        // 诊断与关于分组
        _sectionTitle(semantic, strings.sectionDiagnostics),
        SurfaceCard(
          padding: const EdgeInsets.symmetric(vertical: 4),
          child: Column(
            children: [
              ListTile(
                leading:
                    Icon(Icons.share_outlined, color: semantic.textSecondary),
                title: Text(strings.shareDiagLog),
                onTap: () =>
                    controller.runAction(controller.bridge.shareDiagLog),
              ),
              const Divider(indent: 16, endIndent: 16),
              ListTile(
                leading:
                    Icon(Icons.delete_outline_rounded, color: semantic.textSecondary),
                title: Text(strings.clearDiagLog),
                onTap: () async {
                  final ok = await showConfirmDialog(
                    context,
                    title: strings.clearDiagLogConfirm,
                    destructive: true,
                  );
                  if (!ok) return;
                  await controller.runAction(controller.bridge.clearDiagLog);
                  if (context.mounted && controller.error == null) {
                    ScaffoldMessenger.of(context).showSnackBar(
                      SnackBar(content: Text(strings.diagLogCleared)),
                    );
                  }
                },
              ),
              const Divider(indent: 16, endIndent: 16),
              ListTile(
                leading: Icon(Icons.system_update_alt_rounded,
                    color: semantic.textSecondary),
                title: Text(strings.checkUpdate),
                subtitle: Text(
                  'v${status.clientVersion}',
                  style:
                      TextStyle(fontSize: 12.5, color: semantic.textSecondary),
                ),
                onTap: () async {
                  await controller.runAction(() async {
                    final policy = await controller.checkVersion();
                    if (!policy.hasUpdate && context.mounted) {
                      ScaffoldMessenger.of(context).showSnackBar(
                        SnackBar(content: Text(strings.alreadyLatest)),
                      );
                    }
                  });
                },
              ),
            ],
          ),
        ),

        const SizedBox(height: 8),
        OutlinedButton.icon(
          style: OutlinedButton.styleFrom(
            foregroundColor: semantic.danger,
            side: BorderSide(color: semantic.danger.withOpacity(0.45)),
          ),
          onPressed: controller.busy
              ? null
              : () async {
                  final ok = await showConfirmDialog(
                    context,
                    title: strings.logoutConfirm,
                    destructive: true,
                  );
                  if (ok) {
                    await controller.logout();
                  }
                },
          icon: const Icon(Icons.logout_rounded),
          label: Text(strings.logoutAction),
        ),
      ],
    );
  }

  Widget _sectionTitle(MobileSemanticColors semantic, String title) {
    return Padding(
      padding: const EdgeInsets.fromLTRB(4, 6, 4, 8),
      child: Text(
        title,
        style: TextStyle(
          fontSize: 12.5,
          fontWeight: FontWeight.w700,
          color: semantic.textSecondary,
        ),
      ),
    );
  }

  Widget _buildMemberBadge(AppStrings strings, MobileSemanticColors semantic) {
    final status = controller.status;
    if (status.isPro || status.memberLevel.toLowerCase() == 'pro') {
      return StatusBadge(
        label: strings.memberPro,
        foreground: semantic.brand,
        background: semantic.brandSoft,
        showDot: false,
        icon: Icons.workspace_premium_rounded,
      );
    }
    if (status.memberLevel.toLowerCase() == 'trial') {
      return StatusBadge(
        label: strings.memberTrial,
        foreground: semantic.warning,
        background: semantic.warningSoft,
        showDot: false,
      );
    }
    return StatusBadge(
      label: strings.memberFree,
      foreground: semantic.textSecondary,
      background: semantic.surfaceSubtle,
      showDot: false,
    );
  }

  Future<void> _showRenameDialog(
      BuildContext context, AppStrings strings) async {
    final currentAlias = controller.currentDevice?.alias ?? '';
    final value = await showDialog<String>(
      context: context,
      builder: (_) => _RenameAliasDialog(initialAlias: currentAlias),
    );
    if (value != null) {
      final ok = await controller.updateCurrentDeviceAlias(value);
      if (ok && context.mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(content: Text(strings.aliasUpdated)),
        );
      }
    }
  }

  Future<void> _showThemePicker(
      BuildContext context, AppStrings strings) async {
    await showModalBottomSheet<void>(
      context: context,
      builder: (ctx) => SafeArea(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            RadioListTile<ThemeMode>(
              title: Text(strings.themeSystem),
              value: ThemeMode.system,
              groupValue: controller.themeMode,
              onChanged: (mode) {
                if (mode != null) controller.setThemeMode(mode);
                Navigator.pop(ctx);
              },
            ),
            RadioListTile<ThemeMode>(
              title: Text(strings.themeLight),
              value: ThemeMode.light,
              groupValue: controller.themeMode,
              onChanged: (mode) {
                if (mode != null) controller.setThemeMode(mode);
                Navigator.pop(ctx);
              },
            ),
            RadioListTile<ThemeMode>(
              title: Text(strings.themeDark),
              value: ThemeMode.dark,
              groupValue: controller.themeMode,
              onChanged: (mode) {
                if (mode != null) controller.setThemeMode(mode);
                Navigator.pop(ctx);
              },
            ),
          ],
        ),
      ),
    );
  }

  Future<void> _showLanguagePicker(
      BuildContext context, AppStrings strings) async {
    await showModalBottomSheet<void>(
      context: context,
      builder: (ctx) => SafeArea(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            RadioListTile<AppLanguage>(
              title: Text(strings.langSystem),
              value: AppLanguage.system,
              groupValue: controller.language,
              onChanged: (lang) {
                if (lang != null) controller.setLanguage(lang);
                Navigator.pop(ctx);
              },
            ),
            RadioListTile<AppLanguage>(
              title: const Text('简体中文'),
              value: AppLanguage.zh,
              groupValue: controller.language,
              onChanged: (lang) {
                if (lang != null) controller.setLanguage(lang);
                Navigator.pop(ctx);
              },
            ),
            RadioListTile<AppLanguage>(
              title: const Text('English'),
              value: AppLanguage.en,
              groupValue: controller.language,
              onChanged: (lang) {
                if (lang != null) controller.setLanguage(lang);
                Navigator.pop(ctx);
              },
            ),
          ],
        ),
      ),
    );
  }

  String _themeLabel(AppStrings strings, ThemeMode mode) {
    switch (mode) {
      case ThemeMode.light:
        return strings.themeLight;
      case ThemeMode.dark:
        return strings.themeDark;
      case ThemeMode.system:
        return strings.themeSystem;
    }
  }

  String _languageLabel(AppStrings strings, AppLanguage language) {
    switch (language) {
      case AppLanguage.zh:
        return '简体中文';
      case AppLanguage.en:
        return 'English';
      case AppLanguage.system:
        return strings.langSystem;
    }
  }
}

/// 独立的本机别名编辑弹窗，确保 TextEditingController 在弹窗退场动画结束后再释放。
class _RenameAliasDialog extends StatefulWidget {
  const _RenameAliasDialog({required this.initialAlias});

  final String initialAlias;

  @override
  State<_RenameAliasDialog> createState() => _RenameAliasDialogState();
}

class _RenameAliasDialogState extends State<_RenameAliasDialog> {
  late final TextEditingController _controller;

  @override
  void initState() {
    super.initState();
    _controller = TextEditingController(text: widget.initialAlias);
  }

  @override
  void dispose() {
    _controller.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final strings = AppStrings.of(context);
    return AlertDialog(
      title: Text(strings.deviceAliasTitle),
      content: TextField(
        controller: _controller,
        autofocus: true,
        maxLength: 64,
        decoration: InputDecoration(hintText: strings.deviceAliasHint),
      ),
      actions: [
        TextButton(
          onPressed: () => Navigator.pop(context),
          child: Text(strings.cancel),
        ),
        FilledButton(
          onPressed: () => Navigator.pop(context, _controller.text.trim()),
          child: Text(strings.save),
        ),
      ],
    );
  }
}
