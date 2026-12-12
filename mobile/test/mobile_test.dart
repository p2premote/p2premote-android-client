import 'dart:async';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:p2premote_mobile/bridge.dart';
import 'package:p2premote_mobile/main.dart';

class TestBridge extends MobileBridge {
  final calls = <String>[];
  Map<String, dynamic> preferences = {'prefer_ipv6': false, 'prefer_tcp': true};
  Map<String, dynamic> state = {
    'logged_in': true,
    'username': 'test',
    'device_id': 1
  };
  Map<String, dynamic> policy = {'has_update': false, 'force_update': false};
  @override
  Stream<Map<String, dynamic>> watch() => const Stream.empty();
  @override
  Future<dynamic> call(String type, [Map<String, dynamic>? data]) async {
    calls.add(type);
    switch (type) {
      case 'Status':
        return state;
      case 'CheckVersion':
        return policy;
      case 'GetDeviceList':
        return [
          {
            'device_id': 2,
            'device_uuid': 'desktop',
            'device_name': 'Desktop',
            'device_type': 'windows',
            'status': 'online'
          },
          {
            'device_id': 3,
            'device_uuid': 'phone',
            'device_name': 'Phone',
            'device_type': 'ios',
            'status': 'online'
          },
        ];
      case 'GetConnectionPreferences':
        return preferences;
      case 'SaveConnectionPreferences':
        preferences = data!;
        return null;
      default:
        return null;
    }
  }
}

void main() {
  testWidgets(
      'registration rejects mismatched passwords before sending a request',
      (tester) async {
    final bridge = TestBridge();
    await tester.pumpWidget(MaterialApp(
        home: AccountPage(bridge: bridge, onAuthenticated: () async {})));
    await tester.tap(find.text('注册账号'));
    await tester.pumpAndSettle();
    await tester.enterText(find.widgetWithText(TextField, '用户名'), 'testuser');
    await tester.enterText(
        find.widgetWithText(TextField, '邮箱'), 'test@example.com');
    await tester.enterText(find.widgetWithText(TextField, '密码'), 'secret1');
    await tester.enterText(find.widgetWithText(TextField, '确认密码'), 'secret2');
    await tester.enterText(find.widgetWithText(TextField, '邮箱验证码'), '123456');
    await tester.testTextInput.receiveAction(TextInputAction.done);
    await tester.scrollUntilVisible(find.text('注册'), 200,
        scrollable: find.byType(Scrollable).first);
    await tester.tap(find.text('注册'));
    await tester.pumpAndSettle();
    expect(find.text('两次输入密码不一致'), findsOneWidget);
    expect(bridge.calls, isNot(contains('RegisterByEmailCode')));
  });

  testWidgets('mobile settings persist only the two supported preferences',
      (tester) async {
    final bridge = TestBridge();
    await tester
        .pumpWidget(MaterialApp(home: ConnectionSettings(bridge: bridge)));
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
    await tester.pumpWidget(MobileApp(bridge: bridge));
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
        'latest_version': '2.0.0'
      };
    await tester.pumpWidget(MobileApp(bridge: bridge));
    await tester.pumpAndSettle();
    expect(find.text('需要更新'), findsOneWidget);
    expect(bridge.calls, isNot(contains('ResumeSession')));
    expect(bridge.calls, isNot(contains('GetDeviceList')));
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('Android handshake and approval states remain cancellable',
      (tester) async {
    final bridge = TestBridge()
      ..state['mobile_tunnel'] = {'state': 'waiting_approval'};
    await tester.pumpWidget(MobileApp(bridge: bridge));
    await tester.pumpAndSettle();
    await tester.tap(find.text('取消连接'));
    await tester.pumpAndSettle();
    expect(bridge.calls, contains('DisconnectActiveTunnel'));
    expect(bridge.calls, isNot(contains('StartActiveTunnelJob')));
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('iOS simulator cannot start a real VPN', (tester) async {
    final bridge = TestBridge()
      ..state['vpn_supported'] = false
      ..state['selected_device_id'] = 2;
    await tester.pumpWidget(MobileApp(bridge: bridge));
    await tester.pumpAndSettle();
    expect(find.textContaining('iOS 模拟器不支持 VPN'), findsOneWidget);
    await tester.tap(find.text('建立连接'));
    await tester.pumpAndSettle();
    expect(bridge.calls, isNot(contains('StartActiveTunnelJob')));
    await tester.pumpWidget(const SizedBox());
  });
}
