import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../core/i18n/app_strings.dart';
import '../core/theme/app_theme.dart';

/// 统一圆角边框卡片容器。
class SurfaceCard extends StatelessWidget {
  const SurfaceCard({
    super.key,
    required this.child,
    this.padding = const EdgeInsets.all(16),
    this.margin = const EdgeInsets.only(bottom: 14),
    this.borderColor,
  });

  final Widget child;
  final EdgeInsetsGeometry padding;
  final EdgeInsetsGeometry margin;
  final Color? borderColor;

  @override
  Widget build(BuildContext context) {
    final semantic = context.colors;
    return Container(
      margin: margin,
      decoration: BoxDecoration(
        color: semantic.surfaceElevated,
        borderRadius: BorderRadius.circular(16),
        border: Border.all(color: borderColor ?? semantic.border),
      ),
      child: Padding(
        padding: padding,
        child: child,
      ),
    );
  }
}

/// 紧凑数据指标瓦片（用于延迟、协议、流量、时长展示）。
class MetricTile extends StatelessWidget {
  const MetricTile({
    super.key,
    required this.label,
    required this.value,
    this.icon,
    this.accentColor,
  });

  final String label;
  final String value;
  final IconData? icon;
  final Color? accentColor;

  @override
  Widget build(BuildContext context) {
    final semantic = context.colors;
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
      decoration: BoxDecoration(
        color: semantic.surfaceSubtle,
        borderRadius: BorderRadius.circular(12),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              if (icon != null) ...[
                Icon(icon, size: 14, color: semantic.textSecondary),
                const SizedBox(width: 4),
              ],
              Expanded(
                child: Text(
                  label,
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: TextStyle(
                    fontSize: 12,
                    color: semantic.textSecondary,
                  ),
                ),
              ),
            ],
          ),
          const SizedBox(height: 4),
          Text(
            value,
            maxLines: 1,
            overflow: TextOverflow.ellipsis,
            style: TextStyle(
              fontSize: 15,
              fontWeight: FontWeight.w700,
              color: accentColor ?? semantic.textPrimary,
            ),
          ),
        ],
      ),
    );
  }
}

/// 可点击一键复制的信息行（虚拟 IP / RDP / VNC / UUID 等）。
class CopyableInfoRow extends StatelessWidget {
  const CopyableInfoRow({
    super.key,
    required this.label,
    required this.value,
    this.icon,
    this.monospace = true,
  });

  final String label;
  final String value;
  final IconData? icon;
  final bool monospace;

  @override
  Widget build(BuildContext context) {
    final semantic = context.colors;
    final strings = AppStrings.of(context);
    return InkWell(
      borderRadius: BorderRadius.circular(10),
      onTap: value.isEmpty
          ? null
          : () async {
              await Clipboard.setData(ClipboardData(text: value));
              if (context.mounted) {
                ScaffoldMessenger.of(context).showSnackBar(
                  SnackBar(
                    content: Text(strings.copied),
                    duration: const Duration(seconds: 2),
                  ),
                );
              }
            },
      child: Padding(
        padding: const EdgeInsets.symmetric(vertical: 8, horizontal: 4),
        child: Row(
          children: [
            if (icon != null) ...[
              Icon(icon, size: 18, color: semantic.brand),
              const SizedBox(width: 10),
            ],
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(
                    label,
                    style: TextStyle(
                      fontSize: 12,
                      color: semantic.textSecondary,
                    ),
                  ),
                  const SizedBox(height: 2),
                  Text(
                    value.isEmpty ? '—' : value,
                    style: TextStyle(
                      fontSize: 14,
                      fontWeight: FontWeight.w600,
                      fontFamily: monospace ? 'monospace' : null,
                      color: semantic.textPrimary,
                    ),
                  ),
                ],
              ),
            ),
            if (value.isNotEmpty)
              Icon(Icons.copy_rounded, size: 18, color: semantic.textSecondary),
          ],
        ),
      ),
    );
  }
}

/// 统一二次确认弹窗。
Future<bool> showConfirmDialog(
  BuildContext context, {
  required String title,
  String? message,
  bool destructive = false,
}) async {
  final strings = AppStrings.of(context);
  final semantic = context.colors;
  final confirmed = await showDialog<bool>(
    context: context,
    builder: (ctx) => AlertDialog(
      title: Text(title),
      content: message != null ? Text(message) : null,
      actions: [
        TextButton(
          onPressed: () => Navigator.pop(ctx, false),
          child: Text(strings.cancel),
        ),
        FilledButton(
          style: destructive
              ? FilledButton.styleFrom(backgroundColor: semantic.danger)
              : null,
          onPressed: () => Navigator.pop(ctx, true),
          child: Text(strings.ok),
        ),
      ],
    ),
  );
  return confirmed == true;
}
