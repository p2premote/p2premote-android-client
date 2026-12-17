import 'dart:async';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:p2premote_mobile/core/i18n/app_strings.dart';
import 'package:p2premote_mobile/core/services/mobile_bridge.dart';
import 'package:p2premote_mobile/main.dart';
import 'package:p2premote_mobile/screens/account_screen.dart';
import 'package:p2premote_mobile/screens/connection_settings_screen.dart';

class TestBridge extends MobileBridge {
  final sessions = [
    for (final id in ['self', 'laptop', 'phone'])
      {
        'id': id,
        'name': id,
        'current': id == 'self',
        'created_at': '2026-12-17T05:00:00Z'
      },
  ];
  final calls = <String>[];
  final callPayloads = <String, Map<String, dynamic>?>{};
  final eventController = StreamController<Map<String, dynamic>>.broadcast();

  Map<String, dynamic> preferences = {'prefer_ipv6': false, 'prefer_tcp': true};
  Map<String, dynamic> state = {
    'logged_in': true,
    'username': 'test',
    'device_id': 1,
    'device_uuid': 'uuid-self-001',
    'client_version': '1.14.1',
    'presence': 'connected',
  };
  Map<String, dynamic> policy = {'has_update': false, 'force_update': false};
  List<Map<String, dynamic>> devices = [
    {
      'device_id': 1,
      'device_uuid': 'uuid-self-001',
      'device_name': 'Pixel 8',
      'device_alias': '我的手机',
      'device_type': 'android',
      'status': 'online',
    },
    {
      'device_id': 2,
      'device_uuid': 'desktop',
      'device_name': 'Desktop',
      'device_type': 'windows',
      'system_version': 'Windows 11',
      'status': 'online',
      'remote_access': {'enabled': true, 'protocol': 'rdp', 'port': 3389},
    },
    {
      'device_id': 3,
      'device_uuid': 'phone',
      'device_name': 'Phone',
      'device_type': 'ios',
      'status': 'online',
    },
    {
      'device_id': 4,
      'device_uuid': 'nas',
      'device_name': 'HomeNAS',
      'device_type': 'linux',
      'system_version': 'Ubuntu 24.04',
      'status': 'offline',
      'wake_available': true,
    },
  ];

  @override
  Stream<Map<String, dynamic>> watch() => eventController.stream;

  @override
  Future<dynamic> call(String type, [Map<String, dynamic>? data]) async {
    calls.add(type);
    callPayloads[type] = data;
    switch (type) {
      case 'GetLoginSessions':
        return sessions.toList();
      case 'RevokeLoginSession':
        final id = data!['id'];
        sessions.removeWhere((row) =>
            id == 'others' ? row['current'] == false : row['id'] == id);
        return null;
      case 'Status':
        return state;
      case 'CheckVersion':
        return policy;
      case 'GetDeviceList':
        return devices;
      case 'GetConnectionPreferences':
        return preferences;
      case 'SaveConnectionPreferences':
        preferences = data!;
        return null;
      case 'WakeDevice':
        return 'sent';
      case 'UpdateDeviceAlias':
        devices[0]['device_alias'] = data?['alias'] ?? '';
        return null;
      default:
        return null;
    }
  }

  void dispose() {
    eventController.close();
  }
}

void main() {
  testWidgets('profile manages sessions and closes on remote logout',
      (tester) async {
    final bridge = TestBridge();
    addTearDown(bridge.dispose);
    await tester
        .pumpWidget(MobileApp(bridge: bridge, initialLanguage: AppLanguage.zh));
    await tester.pumpAndSettle();
    await tester.tap(find.text('我的').last);
    await tester.pumpAndSettle();
    expect(find.text('登录设备管理'), findsNothing);
    await tester.ensureVisible(find.text('设置'));
    await tester.tap(find.text('设置'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('登录设备管理'));
    await tester.pumpAndSettle();
    expect(find.text('当前登录'), findsOneWidget);
    expect(find.text('退出登录'), findsNWidgets(2));
    await tester.tap(find.text('退出登录').first);
    await tester.pumpAndSettle();
    await tester.tap(find.text('取消'));
    await tester.pumpAndSettle();
    expect(bridge.sessions, hasLength(3));
    await tester.tap(find.text('退出登录').first);
    await tester.pumpAndSettle();
    await tester.tap(find.widgetWithText(FilledButton, '退出登录'));
    await tester.pumpAndSettle();
    expect(find.text('laptop'), findsNothing);
    expect(find.text('phone'), findsOneWidget);
    await tester.tap(find.text('退出其他所有设备'));
    await tester.pumpAndSettle();
    await tester.tap(find.widgetWithText(FilledButton, '退出登录'));
    await tester.pumpAndSettle();
    expect(bridge.sessions.single['id'], 'self');
    expect(find.text('退出登录'), findsNothing);
    bridge.eventController.add({'kind': 'session_revoked', 'data': {}});
    await tester.pumpAndSettle();
    expect(find.byType(AccountScreen), findsOneWidget);
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets(
      'registration rejects mismatched passwords before sending a request',
      (tester) async {
    final bridge = TestBridge();
    addTearDown(bridge.dispose);
    await tester.pumpWidget(MaterialApp(
      home: AccountScreen(bridge: bridge, onAuthenticated: () async {}),
    ));
    await tester.tap(find.text('注册账号'));
    await tester.pumpAndSettle();
    await tester.enterText(find.widgetWithText(TextField, '用户名'), 'testuser');
    await tester.enterText(
      find.widgetWithText(TextField, '邮箱'),
      'test@example.com',
    );
    await tester.enterText(find.widgetWithText(TextField, '密码'), 'secret1');
    await tester.enterText(find.widgetWithText(TextField, '确认密码'), 'secret2');
    await tester.enterText(find.widgetWithText(TextField, '邮箱验证码'), '123456');
    await tester.testTextInput.receiveAction(TextInputAction.done);
    await tester.ensureVisible(find.text('注册'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('注册'));
    await tester.pumpAndSettle();
    expect(find.text('两次输入密码不一致'), findsOneWidget);
    expect(bridge.calls, isNot(contains('RegisterByEmailCode')));
  });

  testWidgets('mobile settings persist only the two supported preferences',
      (tester) async {
    final bridge = TestBridge();
    addTearDown(bridge.dispose);
    await tester.pumpWidget(
      MaterialApp(home: ConnectionSettingsScreen(bridge: bridge)),
    );
    await tester.pumpAndSettle();
    expect(find.text('IPv6 优先'), findsOneWidget);
    expect(find.text('TCP 优先'), findsOneWidget);
    expect(find.textContaining('绕过'), findsNothing);
    await tester.tap(find.text('IPv6 优先'));
    await tester.pumpAndSettle();
    expect(bridge.preferences, {'prefer_ipv6': true, 'prefer_tcp': true});
  });

  testWidgets('mobile devices cannot be selected as a passive target',
      (tester) async {
    final bridge = TestBridge();
    addTearDown(bridge.dispose);
    await tester.pumpWidget(
      MobileApp(bridge: bridge, initialLanguage: AppLanguage.zh),
    );
    await tester.pumpAndSettle();
    await tester.tap(find.text('设备').last);
    await tester.pumpAndSettle();
    await tester.tap(find.text('Phone'));
    await tester.pumpAndSettle();
    expect(find.text('Phone'), findsOneWidget);
    expect(bridge.calls, isNot(contains('StartActiveTunnelJob')));
    await tester.tap(find.text('Desktop'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('建立连接'));
    await tester.pumpAndSettle();
    expect(bridge.calls, contains('StartActiveTunnelJob'));
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('forced update does not restore the online session',
      (tester) async {
    final bridge = TestBridge()
      ..policy = {
        'has_update': true,
        'force_update': true,
        'min_supported_version': '2.0.0',
        'latest_version': '2.0.0',
      };
    addTearDown(bridge.dispose);
    await tester.pumpWidget(
      MobileApp(bridge: bridge, initialLanguage: AppLanguage.zh),
    );
    await tester.pumpAndSettle();
    expect(find.text('需要更新'), findsWidgets);
    expect(bridge.calls, isNot(contains('ResumeSession')));
    expect(bridge.calls, isNot(contains('GetDeviceList')));
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('Android handshake and approval states remain cancellable',
      (tester) async {
    final bridge = TestBridge()
      ..state['mobile_tunnel'] = {'state': 'waiting_approval'};
    addTearDown(bridge.dispose);
    await tester.pumpWidget(
      MobileApp(bridge: bridge, initialLanguage: AppLanguage.zh),
    );
    await tester.pump(const Duration(milliseconds: 200));
    await tester.tap(find.text('取消连接'));
    await tester.pump(const Duration(milliseconds: 200));
    expect(bridge.calls, contains('DisconnectActiveTunnel'));
    expect(bridge.calls, isNot(contains('StartActiveTunnelJob')));
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('iOS simulator cannot start a real VPN', (tester) async {
    final bridge = TestBridge()
      ..state['vpn_supported'] = false
      ..state['selected_device_id'] = 2;
    addTearDown(bridge.dispose);
    await tester.pumpWidget(
      MobileApp(bridge: bridge, initialLanguage: AppLanguage.zh),
    );
    await tester.pumpAndSettle();
    expect(find.textContaining('iOS 模拟器不支持 VPN'), findsOneWidget);
    await tester.tap(find.text('建立连接'));
    await tester.pumpAndSettle();
    expect(bridge.calls, isNot(contains('StartActiveTunnelJob')));
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('connected tunnel displays metrics and handles speed test events',
      (tester) async {
    final bridge = TestBridge()
      ..state['selected_device_id'] = 2
      ..state['mobile_tunnel'] = {
        'state': 'connected',
        'message': '隧道已就绪',
        'virtual_ip': '10.66.0.2',
        'peer_virtual_ip': '10.66.0.1',
        'network': 'udp4',
        'latency_ms': 24,
        'rx_bytes': 4096,
        'tx_bytes': 2048,
      };
    addTearDown(bridge.dispose);
    await tester.pumpWidget(
      MobileApp(bridge: bridge, initialLanguage: AppLanguage.zh),
    );
    await tester.pumpAndSettle();

    expect(find.text('10.66.0.1'), findsOneWidget);
    expect(find.text('10.66.0.1:3389'), findsOneWidget);
    expect(find.text('24 ms'), findsOneWidget);
    expect(find.text('UDP4'), findsOneWidget);

    bridge.eventController.add({
      'kind': 'speed_test',
      'data': {
        'running': false,
        'speed_success': true,
        'speed_download_mbps': 125.6,
        'speed_upload_mbps': 48.2,
      },
    });
    await tester.pumpAndSettle();
    await tester.scrollUntilVisible(
      find.text('125.6 Mbps'),
      200,
      scrollable: find.byType(Scrollable).first,
    );
    expect(find.text('125.6 Mbps'), findsOneWidget);
    expect(find.text('48.2 Mbps'), findsOneWidget);
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets(
      'profile supports switching language to English and editing alias',
      (tester) async {
    final bridge = TestBridge();
    addTearDown(bridge.dispose);
    await tester.pumpWidget(
      MobileApp(bridge: bridge, initialLanguage: AppLanguage.zh),
    );
    await tester.pumpAndSettle();

    await tester.tap(find.text('我的').last);
    await tester.pumpAndSettle();

    // 验证修改本机别名弹窗预填原别名
    await tester.tap(find.text('修改本机别名'));
    await tester.pumpAndSettle();
    expect(find.text('我的手机'), findsOneWidget);
    await tester.enterText(find.byType(TextField), '主力手机');
    await tester.tap(find.text('保存'));
    await tester.pumpAndSettle();
    expect(bridge.callPayloads['UpdateDeviceAlias']?['alias'], '主力手机');

    // 验证切换为英文界面
    await tester.ensureVisible(find.text('界面语言'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('界面语言'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('English'));
    await tester.pumpAndSettle();
    expect(find.text('Profile'), findsWidgets);
    expect(find.text('Settings'), findsOneWidget);
    await tester.pumpWidget(const SizedBox());
  });
}
