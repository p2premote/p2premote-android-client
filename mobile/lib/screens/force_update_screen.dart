import 'package:flutter/material.dart';

import '../core/i18n/app_strings.dart';
import '../core/models/app_status.dart';
import '../core/theme/app_theme.dart';
import '../widgets/surface_card.dart';

/// 强制更新拦截页：当客户端版本低于最低支持版本时阻断使用并引导下载。
class ForceUpdateScreen extends StatelessWidget {
  const ForceUpdateScreen({
    super.key,
    required this.policy,
    required this.onDownload,
  });

  final VersionPolicy? policy;
  final VoidCallback onDownload;

  @override
  Widget build(BuildContext context) {
    final strings = AppStrings.of(context);
    final semantic = context.colors;

    return Scaffold(
      appBar: AppBar(title: Text(strings.updateRequiredTitle)),
      body: SafeArea(
        child: Center(
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 460),
            child: ListView(
              shrinkWrap: true,
              padding: const EdgeInsets.all(20),
              children: [
                SurfaceCard(
                  padding: const EdgeInsets.all(24),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.stretch,
                    children: [
                      Align(
                        alignment: Alignment.centerLeft,
                        child: Container(
                          width: 52,
                          height: 52,
                          decoration: BoxDecoration(
                            color: semantic.warningSoft,
                            borderRadius: BorderRadius.circular(14),
                          ),
                          child: Icon(
                            Icons.system_update_rounded,
                            color: semantic.warning,
                            size: 28,
                          ),
                        ),
                      ),
                      const SizedBox(height: 16),
                      Text(
                        strings.updateRequiredTitle,
                        style: TextStyle(
                          fontSize: 20,
                          fontWeight: FontWeight.w700,
                          color: semantic.textPrimary,
                        ),
                      ),
                      const SizedBox(height: 8),
                      Text(
                        strings.updateRequiredHint(
                            policy?.minSupportedVersion ?? ''),
                        style: TextStyle(
                          fontSize: 14,
                          height: 1.5,
                          color: semantic.textSecondary,
                        ),
                      ),
                      if ((policy?.releaseNotes ?? '').trim().isNotEmpty) ...[
                        const SizedBox(height: 16),
                        Container(
                          padding: const EdgeInsets.all(14),
                          decoration: BoxDecoration(
                            color: semantic.surfaceSubtle,
                            borderRadius: BorderRadius.circular(12),
                          ),
                          child: Text(
                            policy!.releaseNotes.trim(),
                            style: TextStyle(
                              fontSize: 13,
                              height: 1.5,
                              color: semantic.textPrimary,
                            ),
                          ),
                        ),
                      ],
                      const SizedBox(height: 20),
                      FilledButton.icon(
                        onPressed: onDownload,
                        icon: const Icon(Icons.download_rounded),
                        label: Text(strings.goDownload),
                      ),
                    ],
                  ),
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }
}
