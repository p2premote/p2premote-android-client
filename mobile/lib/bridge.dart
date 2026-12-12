import 'dart:convert';
import 'package:flutter/services.dart';

class MobileBridge {
  static const channel = MethodChannel('top.p2premote/mobile');
  static const events = EventChannel('top.p2premote/mobile-events');

  Stream<Map<String, dynamic>> watch() => events.receiveBroadcastStream().map(
      (value) => Map<String, dynamic>.from(jsonDecode(value as String) as Map));

  Future<dynamic> call(String type, [Map<String, dynamic>? data]) async {
    try {
      final response = await channel.invokeMethod<String>(
          'command', jsonEncode({'t': type, if (data != null) 'c': data}));
      if (response == null) throw Exception('客户端没有返回结果');
      final envelope = jsonDecode(response) as Map<String, dynamic>;
      final body = envelope['c'] as Map<String, dynamic>;
      if (body['ok'] != true) throw Exception(body['message'] ?? '操作失败');
      return body['data'];
    } on PlatformException catch (error) {
      throw Exception(error.message ?? '操作失败');
    }
  }
}
