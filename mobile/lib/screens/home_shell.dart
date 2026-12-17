import 'package:flutter/material.dart';

import '../core/i18n/app_strings.dart';
import '../core/state/mobile_controller.dart';
import '../core/theme/app_theme.dart';
import 'account_screen.dart';
import 'connect_screen.dart';
import 'devices_screen.dart';
import 'force_update_screen.dart';
import 'profile_screen.dart';

/// 手机端主容器：统一监听应用前后台生命周期、路由分发与底部三栏导航。
class HomeShell extends StatefulWidget {
  const HomeShell({super.key, required this.controller});

  final MobileController controller;

  @override
  State<HomeShell> createState() => _HomeShellState();
}

class _HomeShellState extends State<HomeShell> with WidgetsBindingObserver {
  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) {
      widget.controller.handleAppResumed();
    }
  }

  @override
  Widget build(BuildContext context) {
    final controller = widget.controller;
    final strings = AppStrings.of(context);
    final semantic = context.colors;

    return AnimatedBuilder(
      animation: controller,
      builder: (context, _) {
        if (controller.loading) {
          return const Scaffold(
            body: Center(child: CircularProgressIndicator()),
          );
        }

        if (controller.forcedUpdate) {
          return ForceUpdateScreen(
            policy: controller.updatePolicy,
            onDownload: () => controller.bridge.openDownloadPage(
              url: controller.updatePolicy?.downloadUrl,
            ),
          );
        }

        if (!controller.status.loggedIn) {
          return AccountScreen(
            bridge: controller.bridge,
            onAuthenticated: controller.initialize,
          );
        }

        final titles = [
          strings.tabConnect,
          strings.tabDevices,
          strings.tabProfile,
        ];

        return Scaffold(
          appBar: AppBar(
            title: Text(titles[controller.currentTab]),
            actions: [
              if (controller.currentTab == 1)
                IconButton(
                  tooltip: strings.refresh,
                  onPressed: controller.busy
                      ? null
                      : () => controller.runAction(controller.refresh),
                  icon: const Icon(Icons.refresh_rounded),
                ),
            ],
          ),
          body: Column(
            children: [
              if (controller.busy) const LinearProgressIndicator(minHeight: 2),
              if (controller.error != null)
                _buildBanner(
                  background: semantic.dangerSoft,
                  foreground: semantic.danger,
                  icon: Icons.error_outline_rounded,
                  message: controller.error!,
                  actions: [
                    TextButton(
                      onPressed: controller.clearError,
                      child: Text(strings.close),
                    ),
                  ],
                ),
              if (controller.updatePolicy != null)
                _buildBanner(
                  background: semantic.brandSoft,
                  foreground: semantic.brand,
                  icon: Icons.new_releases_outlined,
                  message: strings
                      .newVersionFound(controller.updatePolicy!.latestVersion),
                  actions: [
                    TextButton(
                      onPressed: () => controller.bridge.openDownloadPage(
                        url: controller.updatePolicy?.downloadUrl,
                      ),
                      child: Text(strings.download),
                    ),
                    TextButton(
                      onPressed: controller.dismissUpdateBanner,
                      child: Text(strings.later),
                    ),
                  ],
                ),
              Expanded(
                child: IndexedStack(
                  index: controller.currentTab,
                  children: [
                    ConnectScreen(controller: controller),
                    DevicesScreen(controller: controller),
                    ProfileScreen(controller: controller),
                  ],
                ),
              ),
            ],
          ),
          bottomNavigationBar: NavigationBar(
            selectedIndex: controller.currentTab,
            onDestinationSelected: controller.setTab,
            destinations: [
              NavigationDestination(
                icon: const Icon(Icons.link_rounded),
                selectedIcon: const Icon(Icons.link_rounded),
                label: strings.tabConnect,
              ),
              NavigationDestination(
                icon: const Icon(Icons.devices_outlined),
                selectedIcon: const Icon(Icons.devices_rounded),
                label: strings.tabDevices,
              ),
              NavigationDestination(
                icon: const Icon(Icons.person_outline_rounded),
                selectedIcon: const Icon(Icons.person_rounded),
                label: strings.tabProfile,
              ),
            ],
          ),
        );
      },
    );
  }

  Widget _buildBanner({
    required Color background,
    required Color foreground,
    required IconData icon,
    required String message,
    required List<Widget> actions,
  }) {
    return Container(
      margin: const EdgeInsets.fromLTRB(16, 4, 16, 8),
      padding: const EdgeInsets.fromLTRB(12, 8, 6, 8),
      decoration: BoxDecoration(
        color: background,
        borderRadius: BorderRadius.circular(12),
      ),
      child: Row(
        children: [
          Icon(icon, color: foreground, size: 18),
          const SizedBox(width: 8),
          Expanded(
            child: Text(
              message,
              style: TextStyle(
                fontSize: 13,
                fontWeight: FontWeight.w500,
                color: foreground,
              ),
            ),
          ),
          ...actions,
        ],
      ),
    );
  }
}
