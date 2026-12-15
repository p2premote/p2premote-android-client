import 'package:flutter_test/flutter_test.dart';
import 'package:p2premote_mobile/core/models/app_status.dart';
import 'package:p2premote_mobile/core/models/device.dart';
import 'package:p2premote_mobile/core/models/tunnel_state.dart';

void main() {
  group('DeviceItem platform detection', () {
    test('detects desktop and mobile operating systems accurately', () {
      expect(
        DeviceItem.detectPlatform('windows', 'Windows 11 Pro'),
        DevicePlatformKind.windows11,
      );
      expect(
        DeviceItem.detectPlatform('windows', 'Windows 10'),
        DevicePlatformKind.windows10,
      );
      expect(
        DeviceItem.detectPlatform('macos', 'macOS 15.1'),
        DevicePlatformKind.macos,
      );
      expect(
        DeviceItem.detectPlatform('linux', 'Ubuntu 24.04 LTS'),
        DevicePlatformKind.ubuntu,
      );
      expect(
        DeviceItem.detectPlatform('linux', 'Kylin V10'),
        DevicePlatformKind.kylin,
      );
      expect(
        DeviceItem.detectPlatform('android', 'Android 14'),
        DevicePlatformKind.android,
      );
      expect(
        DeviceItem.detectPlatform('ios', 'iOS 18.2'),
        DevicePlatformKind.ios,
      );
    });

    test('prefers alias over device name', () {
      final device = DeviceItem.fromMap({
        'device_id': 7,
        'device_name': 'DESKTOP-ABC',
        'device_alias': '办公室主机',
        'device_type': 'windows',
        'status': 'online',
      });
      expect(device.displayName('未命名'), '办公室主机');
      expect(device.isOnline, isTrue);
      expect(device.isMobile, isFalse);
    });
  });

  group('TunnelSnapshot & formatters', () {
    test('parses tunnel snapshot and active states', () {
      final snapshot = TunnelSnapshot.fromMap({
        'state': 'connected',
        'virtual_ip': '10.66.0.2',
        'peer_virtual_ip': '10.66.0.1',
        'exposed_lan': '192.168.1.0/24, 10.0.0.0/24',
        'network': 'udp4',
        'latency_ms': 28,
        'rx_bytes': 1536,
        'tx_bytes': 2097152,
      });
      expect(snapshot.isConnected, isTrue);
      expect(snapshot.isActive, isTrue);
      expect(snapshot.exposedLanList, ['192.168.1.0/24', '10.0.0.0/24']);
      expect(formatByteSize(snapshot.rxBytes), '1.5 KB');
      expect(formatByteSize(snapshot.txBytes), '2.00 MB');
    });

    test('formats duration cleanly', () {
      expect(formatDuration(const Duration(seconds: 65)), '01:05');
      expect(
        formatDuration(const Duration(hours: 2, minutes: 3, seconds: 4)),
        '02:03:04',
      );
    });

    test('treats zero selected_device_id as null in AppStatus', () {
      final status = AppStatus.fromMap({
        'logged_in': true,
        'selected_device_id': 0,
      });
      expect(status.selectedDeviceId, isNull);
    });

    test('formats ISO-8601 expiry timestamps into concise local date-time', () {
      final formatted =
          formatDateTimeLabel('2026-04-28T16:28:58.451025+08:00');
      expect(RegExp(r'^\d{4}-\d{2}-\d{2} \d{2}:\d{2}$').hasMatch(formatted),
          isTrue);
      expect(formatDateTimeLabel('2026-04-28'), '2026-04-28');
      expect(formatDateTimeLabel('invalid-date'), 'invalid-date');
      expect(formatDateTimeLabel(''), '');
    });
  });
}
