import 'package:flutter/material.dart';

/// 手机端语义配色扩展，用于统一浅色与深色模式下的状态和卡片层次。
class MobileSemanticColors extends ThemeExtension<MobileSemanticColors> {
  const MobileSemanticColors({
    required this.brand,
    required this.brandSoft,
    required this.surfaceElevated,
    required this.surfaceSubtle,
    required this.border,
    required this.textPrimary,
    required this.textSecondary,
    required this.textMuted,
    required this.online,
    required this.success,
    required this.successSoft,
    required this.warning,
    required this.warningSoft,
    required this.danger,
    required this.dangerSoft,
    required this.info,
    required this.infoSoft,
  });

  final Color brand;
  final Color brandSoft;
  final Color surfaceElevated;
  final Color surfaceSubtle;
  final Color border;
  final Color textPrimary;
  final Color textSecondary;
  final Color textMuted;
  final Color online;
  final Color success;
  final Color successSoft;
  final Color warning;
  final Color warningSoft;
  final Color danger;
  final Color dangerSoft;
  final Color info;
  final Color infoSoft;

  static const light = MobileSemanticColors(
    brand: Color(0xff0067c0),
    brandSoft: Color(0xffe8f3fc),
    surfaceElevated: Color(0xffffffff),
    surfaceSubtle: Color(0xfff1f5f9),
    border: Color(0xffe2e8f0),
    textPrimary: Color(0xff0f172a),
    textSecondary: Color(0xff475569),
    textMuted: Color(0xff94a3b8),
    online: Color(0xff0f766e),
    success: Color(0xff0f7b0f),
    successSoft: Color(0xffe6f4ea),
    warning: Color(0xff9d5d00),
    warningSoft: Color(0xfffef3c7),
    danger: Color(0xffc42b1c),
    dangerSoft: Color(0xfffee2e2),
    info: Color(0xff0369a1),
    infoSoft: Color(0xffe0f2fe),
  );

  static const dark = MobileSemanticColors(
    brand: Color(0xff60a5fa),
    brandSoft: Color(0xff172554),
    surfaceElevated: Color(0xff1c212b),
    surfaceSubtle: Color(0xff252c38),
    border: Color(0xff2e3748),
    textPrimary: Color(0xfff1f5f9),
    textSecondary: Color(0xff94a3b8),
    textMuted: Color(0xff64748b),
    online: Color(0xff5eead4),
    success: Color(0xff6ccb6c),
    successSoft: Color(0xff14532d),
    warning: Color(0xfff2b544),
    warningSoft: Color(0xff451a03),
    danger: Color(0xffff8a80),
    dangerSoft: Color(0xff450a0a),
    info: Color(0xff38bdf8),
    infoSoft: Color(0xff0c4a6e),
  );

  @override
  MobileSemanticColors copyWith({
    Color? brand,
    Color? brandSoft,
    Color? surfaceElevated,
    Color? surfaceSubtle,
    Color? border,
    Color? textPrimary,
    Color? textSecondary,
    Color? textMuted,
    Color? online,
    Color? success,
    Color? successSoft,
    Color? warning,
    Color? warningSoft,
    Color? danger,
    Color? dangerSoft,
    Color? info,
    Color? infoSoft,
  }) {
    return MobileSemanticColors(
      brand: brand ?? this.brand,
      brandSoft: brandSoft ?? this.brandSoft,
      surfaceElevated: surfaceElevated ?? this.surfaceElevated,
      surfaceSubtle: surfaceSubtle ?? this.surfaceSubtle,
      border: border ?? this.border,
      textPrimary: textPrimary ?? this.textPrimary,
      textSecondary: textSecondary ?? this.textSecondary,
      textMuted: textMuted ?? this.textMuted,
      online: online ?? this.online,
      success: success ?? this.success,
      successSoft: successSoft ?? this.successSoft,
      warning: warning ?? this.warning,
      warningSoft: warningSoft ?? this.warningSoft,
      danger: danger ?? this.danger,
      dangerSoft: dangerSoft ?? this.dangerSoft,
      info: info ?? this.info,
      infoSoft: infoSoft ?? this.infoSoft,
    );
  }

  @override
  MobileSemanticColors lerp(
      covariant ThemeExtension<MobileSemanticColors>? other, double t) {
    if (other is! MobileSemanticColors) return this;
    return MobileSemanticColors(
      brand: Color.lerp(brand, other.brand, t)!,
      brandSoft: Color.lerp(brandSoft, other.brandSoft, t)!,
      surfaceElevated: Color.lerp(surfaceElevated, other.surfaceElevated, t)!,
      surfaceSubtle: Color.lerp(surfaceSubtle, other.surfaceSubtle, t)!,
      border: Color.lerp(border, other.border, t)!,
      textPrimary: Color.lerp(textPrimary, other.textPrimary, t)!,
      textSecondary: Color.lerp(textSecondary, other.textSecondary, t)!,
      textMuted: Color.lerp(textMuted, other.textMuted, t)!,
      online: Color.lerp(online, other.online, t)!,
      success: Color.lerp(success, other.success, t)!,
      successSoft: Color.lerp(successSoft, other.successSoft, t)!,
      warning: Color.lerp(warning, other.warning, t)!,
      warningSoft: Color.lerp(warningSoft, other.warningSoft, t)!,
      danger: Color.lerp(danger, other.danger, t)!,
      dangerSoft: Color.lerp(dangerSoft, other.dangerSoft, t)!,
      info: Color.lerp(info, other.info, t)!,
      infoSoft: Color.lerp(infoSoft, other.infoSoft, t)!,
    );
  }
}

/// 便捷访问语义色扩展。
extension MobileThemeContext on BuildContext {
  MobileSemanticColors get colors =>
      Theme.of(this).extension<MobileSemanticColors>() ??
      (Theme.of(this).brightness == Brightness.dark
          ? MobileSemanticColors.dark
          : MobileSemanticColors.light);
}

/// 构建 p2pRemote 手机端主题（浅色与深色统一品牌色 #0067C0）。
ThemeData buildMobileTheme(Brightness brightness) {
  final isDark = brightness == Brightness.dark;
  final semantic = isDark ? MobileSemanticColors.dark : MobileSemanticColors.light;
  final scaffoldBg = isDark ? const Color(0xff11151c) : const Color(0xfff4f6fa);

  final scheme = ColorScheme.fromSeed(
    seedColor: const Color(0xff0067c0),
    brightness: brightness,
  ).copyWith(
    primary: semantic.brand,
    onPrimary: isDark ? const Color(0xff0b1220) : Colors.white,
    primaryContainer: semantic.brandSoft,
    onPrimaryContainer: semantic.brand,
    secondary: semantic.brand,
    surface: semantic.surfaceElevated,
    onSurface: semantic.textPrimary,
    onSurfaceVariant: semantic.textSecondary,
    outline: semantic.border,
    outlineVariant: semantic.border,
    error: semantic.danger,
    surfaceTint: Colors.transparent,
  );

  final radius = BorderRadius.circular(16);
  final inputRadius = BorderRadius.circular(12);

  return ThemeData(
    useMaterial3: true,
    brightness: brightness,
    colorScheme: scheme,
    scaffoldBackgroundColor: scaffoldBg,
    extensions: [semantic],
    appBarTheme: AppBarTheme(
      backgroundColor: scaffoldBg,
      foregroundColor: semantic.textPrimary,
      surfaceTintColor: Colors.transparent,
      elevation: 0,
      scrolledUnderElevation: 0,
      centerTitle: false,
      titleTextStyle: TextStyle(
        color: semantic.textPrimary,
        fontSize: 20,
        fontWeight: FontWeight.w700,
        letterSpacing: -0.2,
      ),
    ),
    cardTheme: CardTheme(
      color: semantic.surfaceElevated,
      elevation: 0,
      surfaceTintColor: Colors.transparent,
      margin: EdgeInsets.zero,
      shape: RoundedRectangleBorder(
        borderRadius: radius,
        side: BorderSide(color: semantic.border),
      ),
    ),
    dividerTheme: DividerThemeData(
      color: semantic.border,
      thickness: 1,
      space: 1,
    ),
    inputDecorationTheme: InputDecorationTheme(
      filled: true,
      fillColor: semantic.surfaceElevated,
      contentPadding: const EdgeInsets.symmetric(horizontal: 14, vertical: 14),
      border: OutlineInputBorder(
        borderRadius: inputRadius,
        borderSide: BorderSide(color: semantic.border),
      ),
      enabledBorder: OutlineInputBorder(
        borderRadius: inputRadius,
        borderSide: BorderSide(color: semantic.border),
      ),
      focusedBorder: OutlineInputBorder(
        borderRadius: inputRadius,
        borderSide: BorderSide(color: semantic.brand, width: 1.5),
      ),
      errorBorder: OutlineInputBorder(
        borderRadius: inputRadius,
        borderSide: BorderSide(color: semantic.danger),
      ),
    ),
    filledButtonTheme: FilledButtonThemeData(
      style: FilledButton.styleFrom(
        minimumSize: const Size.fromHeight(48),
        shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(12)),
        textStyle: const TextStyle(fontSize: 15, fontWeight: FontWeight.w600),
      ),
    ),
    outlinedButtonTheme: OutlinedButtonThemeData(
      style: OutlinedButton.styleFrom(
        minimumSize: const Size.fromHeight(46),
        side: BorderSide(color: semantic.border),
        shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(12)),
        textStyle: const TextStyle(fontSize: 14, fontWeight: FontWeight.w600),
      ),
    ),
    navigationBarTheme: NavigationBarThemeData(
      backgroundColor: semantic.surfaceElevated,
      surfaceTintColor: Colors.transparent,
      indicatorColor: semantic.brandSoft,
      height: 68,
      labelTextStyle: MaterialStateProperty.resolveWith((states) {
        final selected = states.contains(MaterialState.selected);
        return TextStyle(
          fontSize: 12,
          fontWeight: selected ? FontWeight.w600 : FontWeight.w500,
          color: selected ? semantic.brand : semantic.textSecondary,
        );
      }),
      iconTheme: MaterialStateProperty.resolveWith((states) {
        final selected = states.contains(MaterialState.selected);
        return IconThemeData(
          size: 22,
          color: selected ? semantic.brand : semantic.textSecondary,
        );
      }),
    ),
    snackBarTheme: SnackBarThemeData(
      behavior: SnackBarBehavior.floating,
      shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(12)),
    ),
    bottomSheetTheme: BottomSheetThemeData(
      backgroundColor: semantic.surfaceElevated,
      surfaceTintColor: Colors.transparent,
      shape: const RoundedRectangleBorder(
        borderRadius: BorderRadius.vertical(top: Radius.circular(24)),
      ),
    ),
  );
}
