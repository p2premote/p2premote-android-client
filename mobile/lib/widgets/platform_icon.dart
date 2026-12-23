import 'package:flutter/material.dart';

import '../core/models/device.dart';
import '../core/theme/app_theme.dart';

/// 操作系统平台图标徽章；plain 模式对齐桌面端无底色状态着色图标。
class PlatformIconBadge extends StatelessWidget {
  const PlatformIconBadge({
    super.key,
    required this.platform,
    this.size = 42,
    this.dimmed = false,
    this.plain = false,
    this.online = true,
    this.connected = false,
    this.connecting = false,
  });

  final DevicePlatformKind platform;
  final double size;
  final bool dimmed;
  final bool plain;
  final bool online;
  final bool connected;
  final bool connecting;

  @override
  Widget build(BuildContext context) {
    final isDark = Theme.of(context).brightness == Brightness.dark;
    final style = _resolveStyle(platform, isDark);

    if (plain) {
      final semantic = context.colors;
      final color = connecting
          ? semantic.warning
          : connected
              ? semantic.success
              : online
                  ? semantic.online
                  : semantic.textMuted;
      return SizedBox(
        width: size,
        height: size,
        child: Center(
          child: Icon(style.icon, color: color, size: size * 0.86),
        ),
      );
    }

    final fgColor = dimmed ? style.foreground.withOpacity(0.5) : style.foreground;
    final bgColor = dimmed ? style.background.withOpacity(0.55) : style.background;

    return Container(
      width: size,
      height: size,
      decoration: BoxDecoration(
        color: bgColor,
        borderRadius: BorderRadius.circular(size * 0.24),
      ),
      child: Icon(style.icon, color: fgColor, size: size * 0.54),
    );
  }

  static _PlatformStyle _resolveStyle(
      DevicePlatformKind platform, bool isDark) {
    switch (platform) {
      case DevicePlatformKind.windows11:
      case DevicePlatformKind.windows10:
      case DevicePlatformKind.windows7:
      case DevicePlatformKind.windows:
        return _PlatformStyle(
          icon: Icons.window_rounded,
          foreground: isDark ? const Color(0xff60a5fa) : const Color(0xff0067c0),
          background: isDark ? const Color(0xff172554) : const Color(0xffe8f3fc),
        );
      case DevicePlatformKind.macos:
        return _PlatformStyle(
          icon: Icons.laptop_mac_rounded,
          foreground: isDark ? const Color(0xffe2e8f0) : const Color(0xff334155),
          background: isDark ? const Color(0xff27303f) : const Color(0xfff1f5f9),
        );
      case DevicePlatformKind.ubuntu:
        return _PlatformStyle(
          icon: Icons.terminal_rounded,
          foreground: isDark ? const Color(0xfffb923c) : const Color(0xffc2410c),
          background: isDark ? const Color(0xff431407) : const Color(0xffffedd5),
        );
      case DevicePlatformKind.kylin:
      case DevicePlatformKind.uos:
      case DevicePlatformKind.deepin:
      case DevicePlatformKind.linux:
        return _PlatformStyle(
          icon: Icons.dns_rounded,
          foreground: isDark ? const Color(0xff2dd4bf) : const Color(0xff0f766e),
          background: isDark ? const Color(0xff134e4a) : const Color(0xffccfbf1),
        );
      case DevicePlatformKind.android:
        return _PlatformStyle(
          icon: Icons.android_rounded,
          foreground: isDark ? const Color(0xff4ade80) : const Color(0xff15803d),
          background: isDark ? const Color(0xff14532d) : const Color(0xffdcfce7),
        );
      case DevicePlatformKind.ios:
        return _PlatformStyle(
          icon: Icons.phone_iphone_rounded,
          foreground: isDark ? const Color(0xffc084fc) : const Color(0xff7e22ce),
          background: isDark ? const Color(0xff3b0764) : const Color(0xfff3e8ff),
        );
      case DevicePlatformKind.unknown:
        return _PlatformStyle(
          icon: Icons.computer_rounded,
          foreground: isDark ? const Color(0xff94a3b8) : const Color(0xff475569),
          background: isDark ? const Color(0xff1e293b) : const Color(0xfff1f5f9),
        );
    }
  }
}

class _PlatformStyle {
  const _PlatformStyle({
    required this.icon,
    required this.foreground,
    required this.background,
  });

  final IconData icon;
  final Color foreground;
  final Color background;
}
