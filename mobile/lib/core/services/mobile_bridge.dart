import 'dart:convert';
import 'package:flutter/services.dart';

import '../models/app_status.dart';
import '../models/device.dart';

/// 原生端事件推送结构（tunnel / speed_test / presence）。
class MobileEvent {
  const MobileEvent({required this.kind, required this.data});

  final String kind;
  final Map<String, dynamic> data;

  factory MobileEvent.fromMap(Map<String, dynamic> map) {
    return MobileEvent(
      kind: '${map['kind'] ?? ''}',
      data: map['data'] is Map
          ? Map<String, dynamic>.from(map['data'] as Map)
          : const {},
    );
  }
}

/// Flutter 与 Android (MobileActivity) / iOS (AppDelegate) 之间的统一桥接。
class MobileBridge {
  static const channel = MethodChannel('top.p2premote/mobile');
  static const events = EventChannel('top.p2premote/mobile-events');

  /// 订阅原生端状态广播流。
  Stream<Map<String, dynamic>> watch() => events.receiveBroadcastStream().map(
        (value) => Map<String, dynamic>.from(jsonDecode(value as String) as Map),
      );

  /// 订阅结构化事件流。
  Stream<MobileEvent> watchEvents() => watch().map(MobileEvent.fromMap);

  /// 发起底层原生命令调用。
  Future<dynamic> call(String type, [Map<String, dynamic>? data]) async {
    try {
      final response = await channel.invokeMethod<String>(
        'command',
        jsonEncode({'t': type, if (data != null) 'c': data}),
      );
      if (response == null) {
        throw Exception('客户端没有返回结果');
      }
      final envelope = jsonDecode(response) as Map<String, dynamic>;
      final body = envelope['c'] as Map<String, dynamic>;
      if (body['ok'] != true) {
        throw Exception(body['message'] ?? '操作失败');
      }
      return body['data'];
    } on PlatformException catch (error) {
      throw Exception(error.message ?? '操作失败');
    }
  }

  // ---- 强类型业务命令封装 ----

  Future<AppStatus> fetchStatus() async {
    final raw = await call('Status');
    return AppStatus.fromMap(Map<String, dynamic>.from(raw as Map));
  }

  Future<VersionPolicy> checkVersion() async {
    final raw = await call('CheckVersion');
    return VersionPolicy.fromMap(Map<String, dynamic>.from(raw as Map));
  }

  Future<void> resumeSession() async {
    await call('ResumeSession');
  }

  Future<List> loginSessions() async => await call('GetLoginSessions') as List;

  Future<void> revokeSession(String id) async {
    await call('RevokeLoginSession', {'id': id});
  }

  Future<List<DeviceItem>> fetchDevices() async {
    final raw = await call('GetDeviceList') as List;
    return raw
        .map((item) => DeviceItem.fromMap(Map<String, dynamic>.from(item as Map)))
        .toList();
  }

  Future<void> selectDevice(int deviceId) async {
    await call('SelectDevice', {'device_id': deviceId});
  }

  Future<String> wakeDevice(int deviceId) async {
    final result = await call('WakeDevice', {'device_id': deviceId});
    return '${result ?? ''}';
  }

  Future<void> updateDeviceAlias(int deviceId, String alias) async {
    await call('UpdateDeviceAlias', {'device_id': deviceId, 'alias': alias});
  }

  Future<void> startActiveTunnel({
    required int peerDeviceId,
    required String peerDeviceUuid,
    required String peerDeviceName,
  }) async {
    await call('StartActiveTunnelJob', {
      'peer_device_id': peerDeviceId,
      'peer_device_uuid': peerDeviceUuid,
      'peer_device_name': peerDeviceName,
    });
  }

  Future<void> disconnectActiveTunnel() async {
    await call('DisconnectActiveTunnel');
  }

  Future<void> testTunnelSpeed() async {
    await call('TestTunnelSpeed');
  }

  Future<ConnectionPreferences> fetchConnectionPreferences() async {
    final raw = await call('GetConnectionPreferences');
    return ConnectionPreferences.fromMap(Map<String, dynamic>.from(raw as Map));
  }

  Future<void> saveConnectionPreferences(ConnectionPreferences prefs) async {
    await call('SaveConnectionPreferences', prefs.toMap());
  }

  Future<void> login({
    required String serverUrl,
    required String identifier,
    required String password,
  }) async {
    await call('Login', {
      'server_url': serverUrl,
      'identifier': identifier,
      'password': password,
    });
  }

  Future<void> sendVerificationCode({
    required String serverUrl,
    required String email,
    required String purpose,
  }) async {
    await call('SendVerificationCode', {
      'server_url': serverUrl,
      'email': email,
      'purpose': purpose,
    });
  }

  Future<void> registerByEmail({
    required String serverUrl,
    required String username,
    required String email,
    required String password,
    required String verificationCode,
    String inviteCode = '',
  }) async {
    await call('RegisterByEmailCode', {
      'server_url': serverUrl,
      'username': username,
      'email': email,
      'password': password,
      'verification_code': verificationCode,
      'invite_code': inviteCode,
    });
  }

  Future<void> resetPasswordByEmail({
    required String serverUrl,
    required String email,
    required String newPassword,
    required String verificationCode,
  }) async {
    await call('ResetPasswordByEmailCode', {
      'server_url': serverUrl,
      'email': email,
      'new_password': newPassword,
      'verification_code': verificationCode,
    });
  }

  Future<void> openDownloadPage({String? url}) async {
    final trimmed = url?.trim() ?? '';
    await call(
      'OpenDownloadPage',
      trimmed.isEmpty ? null : {'url': trimmed},
    );
  }

  Future<void> openNotificationSettings() async {
    await call('OpenNotificationSettings');
  }

  Future<void> shareDiagLog() async {
    await call('ShareDiagLog');
  }

  Future<void> clearDiagLog() async {
    await call('ClearDiagLog');
  }

  Future<void> logout() async {
    await call('Logout');
  }
}
