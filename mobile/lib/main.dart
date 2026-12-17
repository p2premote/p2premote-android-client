import 'package:flutter/material.dart';

import 'core/i18n/app_strings.dart';
import 'core/services/mobile_bridge.dart';
import 'core/state/mobile_controller.dart';
import 'core/theme/app_theme.dart';
import 'screens/home_shell.dart';

void main() => runApp(const MobileApp());

/// p2pRemote 手机端根组件，装配浅色/深色主题、中英文文案与全局控制器。
class MobileApp extends StatefulWidget {
  const MobileApp({
    super.key,
    this.bridge,
    this.initialLanguage = AppLanguage.system,
  });

  final MobileBridge? bridge;
  final AppLanguage initialLanguage;

  @override
  State<MobileApp> createState() => _MobileAppState();
}

class _MobileAppState extends State<MobileApp> {
  late final MobileController _controller;
  final _navigator = GlobalKey<NavigatorState>();
  bool _signedIn = false;

  void _onLoginChanged() {
    final signedIn = _controller.status.loggedIn;
    if (_signedIn && !signedIn) {
      _navigator.currentState?.popUntil((route) => route.isFirst);
    }
    _signedIn = signedIn;
  }

  @override
  void initState() {
    super.initState();
    _controller = MobileController(bridge: widget.bridge ?? MobileBridge());
    _controller.setLanguage(widget.initialLanguage);
    _controller.addListener(_onLoginChanged);
    _controller.start();
  }

  @override
  void dispose() {
    _controller.dispose();
    super.dispose();
  }

  bool _resolveIsEnglish() {
    switch (_controller.language) {
      case AppLanguage.en:
        return true;
      case AppLanguage.zh:
        return false;
      case AppLanguage.system:
        final platformLocale =
            WidgetsBinding.instance.platformDispatcher.locale;
        return platformLocale.languageCode.toLowerCase() == 'en';
    }
  }

  @override
  Widget build(BuildContext context) {
    return AnimatedBuilder(
      animation: _controller,
      builder: (context, _) {
        final strings = AppStrings(_resolveIsEnglish());
        return AppStringsScope(
          strings: strings,
          child: MaterialApp(
            navigatorKey: _navigator,
            title: strings.appName,
            debugShowCheckedModeBanner: false,
            theme: buildMobileTheme(Brightness.light),
            darkTheme: buildMobileTheme(Brightness.dark),
            themeMode: _controller.themeMode,
            home: HomeShell(controller: _controller),
          ),
        );
      },
    );
  }
}
