import 'dart:async';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'bridge.dart';

void main() => runApp(const MobileApp());

class MobileApp extends StatelessWidget {
  const MobileApp({super.key, this.bridge});
  final MobileBridge? bridge;
  @override
  Widget build(BuildContext context) => MaterialApp(
        title: 'p2pRemote',
        debugShowCheckedModeBanner: false,
        theme: ThemeData(
          useMaterial3: true,
          colorSchemeSeed: const Color(0xff2563eb),
          scaffoldBackgroundColor: const Color(0xfff5f7fb),
          inputDecorationTheme:
              const InputDecorationTheme(border: OutlineInputBorder()),
        ),
        home: MobileHome(bridge: bridge ?? MobileBridge()),
      );
}

class MobileHome extends StatefulWidget {
  const MobileHome({super.key, required this.bridge});
  final MobileBridge bridge;
  @override
  State<MobileHome> createState() => _MobileHomeState();
}

class _MobileHomeState extends State<MobileHome> with WidgetsBindingObserver {
  Map<String, dynamic> status = {}, tunnel = {}, speed = {};
  List<Map<String, dynamic>> devices = [];
  StreamSubscription<Map<String, dynamic>>? subscription;
  Timer? polling;
  bool loading = true, busy = false, forcedUpdate = false;
  String? error;
  int page = 0;
  int? selectedId;
  Map<String, dynamic>? update;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    subscription = widget.bridge.watch().listen((event) {
      if (!mounted) return;
      final data = Map<String, dynamic>.from(event['data'] as Map? ?? {});
      setState(() {
        if (event['kind'] == 'tunnel') tunnel = data;
        if (event['kind'] == 'speed_test') speed = data;
        if (event['kind'] == 'presence') status['presence'] = data['state'];
      });
    }, onError: (Object e) {
      if (mounted) setState(() => error = '$e');
    });
    initialize();
    polling = Timer.periodic(const Duration(seconds: 10), (_) {
      if (status['logged_in'] == true && !busy && !forcedUpdate) run(refresh);
    });
  }

  Future<void> initialize() async {
    try {
      status =
          Map<String, dynamic>.from(await widget.bridge.call('Status') as Map);
      selectedId = (status['selected_device_id'] as num?)?.toInt();
      try {
        await checkVersion();
      } catch (_) {
        // Account operations check the policy again before signing in.
      }
      if (!forcedUpdate && status['logged_in'] == true) {
        await widget.bridge.call('ResumeSession');
        await refresh();
      }
    } catch (e) {
      error = '$e';
    } finally {
      if (mounted) setState(() => loading = false);
    }
  }

  Future<void> refresh() async {
    final result = await widget.bridge.call('GetDeviceList') as List;
    final state = await widget.bridge.call('Status') as Map;
    if (!mounted) return;
    setState(() {
      devices = result.map((e) => Map<String, dynamic>.from(e as Map)).toList();
      status = Map<String, dynamic>.from(state);
      tunnel =
          Map<String, dynamic>.from(status['mobile_tunnel'] as Map? ?? tunnel);
    });
  }

  Future<void> checkVersion() async {
    final policy = Map<String, dynamic>.from(
        await widget.bridge.call('CheckVersion') as Map);
    if (!mounted) return;
    setState(() {
      forcedUpdate = policy['force_update'] == true;
      update = policy['has_update'] == true ? policy : null;
    });
  }

  Future<void> run(Future<void> Function() action) async {
    if (busy) return;
    setState(() {
      busy = true;
      error = null;
    });
    try {
      await action();
    } catch (e) {
      if (mounted) setState(() => error = '$e'.replaceFirst('Exception: ', ''));
    } finally {
      if (mounted) setState(() => busy = false);
    }
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    polling?.cancel();
    subscription?.cancel();
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed &&
        !loading &&
        !busy &&
        !forcedUpdate &&
        status['logged_in'] == true) {
      run(refresh);
    }
  }

  Map<String, dynamic>? get selected {
    for (final device in devices) {
      if (device['device_id'] == selectedId) return device;
    }
    return null;
  }

  bool get connected => tunnel['state'] == 'connected';
  bool get active => [
        'requesting_vpn',
        'preparing',
        'exchanging',
        'punching',
        'configuring',
        'connecting',
        'waiting_approval',
        'handshaking',
        'connected',
        'degraded',
        'stopping'
      ].contains(tunnel['state']);

  @override
  Widget build(BuildContext context) {
    if (loading) {
      return const Scaffold(body: Center(child: CircularProgressIndicator()));
    }
    if (forcedUpdate) {
      return Scaffold(
          appBar: AppBar(title: const Text('需要更新')),
          body: Padding(
              padding: const EdgeInsets.all(24),
              child: Column(
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    Text(
                        '请升级到 ${update?['min_supported_version'] ?? ''} 或更新版本后继续使用。'),
                    const SizedBox(height: 12),
                    Text('${update?['release_notes'] ?? ''}'),
                    FilledButton(
                        onPressed: () => widget.bridge.call('OpenDownloadPage'),
                        child: const Text('前往下载')),
                  ])));
    }
    if (status['logged_in'] != true) {
      return AccountPage(
          bridge: widget.bridge,
          onAuthenticated: () async {
            await initialize();
            if (mounted) setState(() {});
          });
    }
    return Scaffold(
      appBar: AppBar(title: Text(['连接', '设备', '我的'][page]), actions: [
        if (page == 1)
          IconButton(
              onPressed: busy ? null : () => run(refresh),
              icon: const Icon(Icons.refresh)),
      ]),
      body: Column(children: [
        if (busy) const LinearProgressIndicator(),
        if (error != null)
          MaterialBanner(content: Text(error!), actions: [
            TextButton(
                onPressed: () => setState(() => error = null),
                child: const Text('关闭'))
          ]),
        if (update != null)
          MaterialBanner(
              content: Text('发现新版本 ${update!['latest_version']}'),
              actions: [
                TextButton(
                    onPressed: () => widget.bridge.call('OpenDownloadPage'),
                    child: const Text('下载')),
                TextButton(
                    onPressed: () => setState(() => update = null),
                    child: const Text('稍后'))
              ]),
        Expanded(child: [connectPage, devicesPage, profilePage][page]()),
      ]),
      bottomNavigationBar: NavigationBar(
          selectedIndex: page,
          onDestinationSelected: (value) => setState(() => page = value),
          destinations: const [
            NavigationDestination(icon: Icon(Icons.link), label: '连接'),
            NavigationDestination(icon: Icon(Icons.devices), label: '设备'),
            NavigationDestination(
                icon: Icon(Icons.person_outline), label: '我的'),
          ]),
    );
  }

  Widget panel(List<Widget> children) => Card(
      margin: const EdgeInsets.only(bottom: 16),
      child: Padding(
          padding: const EdgeInsets.all(18),
          child: Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: children)));

  String deviceName(Map<String, dynamic> d) =>
      '${d['device_alias'] ?? ''}'.isNotEmpty
          ? '${d['device_alias']}'
          : '${d['device_name'] ?? '未命名设备'}';
  Future<void> copy(String value) async {
    await Clipboard.setData(ClipboardData(text: value));
    if (mounted) {
      ScaffoldMessenger.of(context)
          .showSnackBar(const SnackBar(content: Text('已复制')));
    }
  }

  Widget connectPage() {
    final target = selected;
    final remote = target?['remote_access'] as Map? ?? {};
    final ip = '${tunnel['peer_virtual_ip'] ?? ''}';
    final state = '${tunnel['state'] ?? 'idle'}';
    return ListView(padding: const EdgeInsets.all(18), children: [
      panel([
        const Text('连接目标', style: TextStyle(color: Colors.grey)),
        ListTile(
            contentPadding: EdgeInsets.zero,
            leading: const Icon(Icons.computer),
            title: Text(target == null ? '选择一台设备' : deviceName(target)),
            subtitle: Text(target == null
                ? '先在设备页选择连接目标'
                : '${target['device_type']} · ${target['status']}'),
            trailing: const Icon(Icons.chevron_right),
            onTap: () => setState(() => page = 1)),
      ]),
      panel([
        Text(
            state == 'stopping'
                ? '正在断开连接'
                : connected
                    ? '已连接'
                    : active
                        ? '正在建立或恢复连接'
                        : '尚未连接',
            style: Theme.of(context).textTheme.titleLarge),
        if ('${tunnel['message'] ?? ''}'.isNotEmpty)
          Padding(
              padding: const EdgeInsets.symmetric(vertical: 12),
              child: Text('${tunnel['message']}')),
        if (connected) ...[
          ListTile(
              contentPadding: EdgeInsets.zero,
              title: const Text('对端虚拟 IP'),
              subtitle: Text(ip),
              trailing: const Icon(Icons.copy),
              onTap: () => copy(ip)),
          if (remote['enabled'] == true)
            ListTile(
                contentPadding: EdgeInsets.zero,
                title: Text(remote['protocol'] == 'vnc' ? 'VNC 地址' : '远程桌面地址'),
                subtitle: Text('$ip:${remote['port']}'),
                trailing: const Icon(Icons.copy),
                onTap: () => copy('$ip:${remote['port']}')),
          if ('${tunnel['exposed_lan'] ?? ''}'.isNotEmpty)
            Text('可访问网段：${tunnel['exposed_lan']}'),
          Text('延迟：${tunnel['latency_ms'] ?? '—'} ms'),
          Text('传输协议：${tunnel['network'] ?? '—'}'),
          Text(
              '下载：${formatBytes(tunnel['rx_bytes'])}　上传：${formatBytes(tunnel['tx_bytes'])}'),
          const SizedBox(height: 16),
        ],
        FilledButton.icon(
            onPressed: busy ||
                    state == 'stopping' ||
                    status['vpn_supported'] == false ||
                    (!active &&
                        (target == null || target['status'] != 'online'))
                ? null
                : () => run(() async {
                      if (active) {
                        await widget.bridge.call('DisconnectActiveTunnel');
                      } else {
                        await widget.bridge.call('StartActiveTunnelJob', {
                          'peer_device_id': target!['device_id'],
                          'peer_device_uuid': target['device_uuid'],
                          'peer_device_name': deviceName(target),
                        });
                      }
                    }),
            icon: Icon(active ? Icons.link_off : Icons.link),
            label: Text(state == 'stopping'
                ? '正在断开'
                : connected
                    ? '断开连接'
                    : active
                        ? (state == 'degraded' ? '取消恢复' : '取消连接')
                        : '建立连接')),
        if (connected)
          OutlinedButton(
              onPressed: busy
                  ? null
                  : () => run(() async {
                        setState(() => speed = {'running': true});
                        try {
                          await widget.bridge.call('TestTunnelSpeed');
                        } catch (_) {
                          if (mounted) setState(() => speed = {});
                          rethrow;
                        }
                      }),
              child: const Text('测试连接速度')),
        if (speed.isNotEmpty)
          Text(speed['running'] == true
              ? '正在测速…'
              : speed['speed_success'] == false
                  ? '测速失败：${speed['message'] ?? ''}'
                  : '下载 ${speed['speed_download_mbps'] ?? '—'} Mbps / 上传 ${speed['speed_upload_mbps'] ?? '—'} Mbps'),
      ]),
      const Text('连接后，可通过其他应用访问对端虚拟 IP 和共享网段。'),
      if (status['vpn_supported'] == false)
        const Text('iOS 模拟器不支持 VPN 隧道，请使用 iPhone 或 iPad 测试连接。'),
    ]);
  }

  Widget devicesPage() {
    final sorted = [...devices]..sort((a, b) =>
        (b['status'] == 'online' ? 1 : 0)
            .compareTo(a['status'] == 'online' ? 1 : 0));
    return RefreshIndicator(
        onRefresh: () => run(refresh),
        child: ListView(
            physics: const AlwaysScrollableScrollPhysics(),
            padding: const EdgeInsets.all(18),
            children: [
              Text(
                  '共 ${devices.length} 台 · ${status['presence'] == 'connected' ? '状态已同步' : '正在同步状态'}'),
              const SizedBox(height: 12),
              for (final d in sorted)
                panel([
                  ListTile(
                      contentPadding: EdgeInsets.zero,
                      leading: Icon(d['device_type'] == 'android' ||
                              d['device_type'] == 'ios'
                          ? Icons.smartphone
                          : Icons.computer),
                      title: Text(deviceName(d)),
                      subtitle: Text(
                          '${d['device_type']} · ${d['status']}${d['device_id'] == status['device_id'] ? ' · 本机' : ''}'),
                      trailing: d['device_id'] == selectedId
                          ? const Icon(Icons.check_circle, color: Colors.blue)
                          : null,
                      onTap: d['device_id'] == status['device_id'] ||
                              ['android', 'ios'].contains(d['device_type']) ||
                              active ||
                              busy
                          ? null
                          : () => run(() async {
                                await widget.bridge.call('SelectDevice',
                                    {'device_id': d['device_id']});
                                if (mounted) {
                                  setState(() {
                                    selectedId =
                                        (d['device_id'] as num).toInt();
                                    page = 0;
                                  });
                                }
                              })),
                  Wrap(spacing: 8, children: [
                    TextButton(
                        onPressed: () => showDialog<void>(
                            context: context,
                            builder: (_) => AlertDialog(
                                    title: Text(deviceName(d)),
                                    content: Text(
                                        '系统：${d['system_version'] ?? ''}\n客户端：${d['client_version'] ?? ''}\n公网 IP：${d['public_ip'] ?? ''}'),
                                    actions: [
                                      TextButton(
                                          onPressed: () =>
                                              Navigator.pop(context),
                                          child: const Text('关闭'))
                                    ])),
                        child: const Text('设备详情')),
                    if (d['status'] != 'online' && d['wake_available'] == true)
                      TextButton(
                          onPressed: busy
                              ? null
                              : () => run(() async {
                                    final result = await widget.bridge.call(
                                        'WakeDevice',
                                        {'device_id': d['device_id']});
                                    if (result != 'sent') {
                                      throw Exception('唤醒失败：$result');
                                    }
                                    if (mounted) {
                                      ScaffoldMessenger.of(context)
                                          .showSnackBar(const SnackBar(
                                              content: Text('唤醒包已发送')));
                                    }
                                  }),
                          child: const Text('唤醒设备')),
                  ]),
                ]),
              if (devices.isEmpty)
                const Padding(padding: EdgeInsets.all(24), child: Text('暂无设备')),
            ]));
  }

  Widget profilePage() =>
      ListView(padding: const EdgeInsets.all(18), children: [
        panel([
          Text('${status['username'] ?? ''}',
              style: Theme.of(context).textTheme.titleLarge),
          Text('会员状态：${status['member_level'] ?? 'free'}'),
          if ('${status['member_expire_time'] ?? ''}'.isNotEmpty)
            Text('会员到期：${status['member_expire_time']}'),
          if ('${status['trial_expire_time'] ?? ''}'.isNotEmpty)
            Text('试用到期：${status['trial_expire_time']}'),
          const SizedBox(height: 12),
          Text('设备 UUID：${status['device_uuid'] ?? ''}'),
          TextButton(
              onPressed: busy ? null : rename, child: const Text('修改本机别名')),
        ]),
        panel([
          if (status['notification_granted'] == false)
            ListTile(
                title: const Text('开启后台连接通知'),
                leading: const Icon(Icons.notifications_outlined),
                onTap: () => run(() async {
                      await widget.bridge.call('OpenNotificationSettings');
                    })),
          ListTile(
              title: const Text('连接设置'),
              trailing: const Icon(Icons.chevron_right),
              onTap: () => Navigator.push<void>(
                  context,
                  MaterialPageRoute(
                      builder: (_) =>
                          ConnectionSettings(bridge: widget.bridge)))),
          ListTile(
              title: const Text('分享诊断日志'),
              leading: const Icon(Icons.share),
              onTap: () => run(() async {
                    await widget.bridge.call('ShareDiagLog');
                  })),
          ListTile(
              title: const Text('清空诊断日志'),
              leading: const Icon(Icons.delete_outline),
              onTap: () async {
                if (await confirm('清空全部诊断日志？')) {
                  await run(() async {
                    await widget.bridge.call('ClearDiagLog');
                  });
                }
              }),
          ListTile(
              title: const Text('检查更新'),
              subtitle: Text('v${status['client_version'] ?? ''}'),
              onTap: () => run(checkVersion)),
        ]),
        OutlinedButton(
            onPressed: busy
                ? null
                : () async {
                    if (!await confirm('断开连接并退出登录？')) return;
                    await run(() async {
                      await widget.bridge.call('Logout');
                      if (mounted) {
                        setState(() {
                          status = {};
                          tunnel = {};
                          speed = {};
                          devices = [];
                          selectedId = null;
                        });
                      }
                    });
                  },
            child: const Text('退出登录')),
      ]);

  Future<bool> confirm(String title) async =>
      await showDialog<bool>(
          context: context,
          builder: (_) => AlertDialog(title: Text(title), actions: [
                TextButton(
                    onPressed: () => Navigator.pop(context, false),
                    child: const Text('取消')),
                FilledButton(
                    onPressed: () => Navigator.pop(context, true),
                    child: const Text('确定')),
              ])) ??
      false;

  Future<void> rename() async {
    final input = TextEditingController();
    final value = await showDialog<String>(
        context: context,
        builder: (_) => AlertDialog(
                title: const Text('本机别名'),
                content: TextField(
                    controller: input, autofocus: true, maxLength: 64),
                actions: [
                  TextButton(
                      onPressed: () => Navigator.pop(context),
                      child: const Text('取消')),
                  FilledButton(
                      onPressed: () =>
                          Navigator.pop(context, input.text.trim()),
                      child: const Text('保存'))
                ]));
    input.dispose();
    if (value != null) {
      await run(() async {
        await widget.bridge.call('UpdateDeviceAlias',
            {'device_id': status['device_id'], 'alias': value});
        await refresh();
      });
    }
  }
}

String formatBytes(dynamic input) {
  final value = (input as num?)?.toDouble() ?? 0;
  if (value < 1024) return '${value.toInt()} B';
  if (value < 1048576) return '${(value / 1024).toStringAsFixed(1)} KB';
  return '${(value / 1048576).toStringAsFixed(1)} MB';
}

class ConnectionSettings extends StatefulWidget {
  const ConnectionSettings({super.key, required this.bridge});
  final MobileBridge bridge;
  @override
  State<ConnectionSettings> createState() => _ConnectionSettingsState();
}

class _ConnectionSettingsState extends State<ConnectionSettings> {
  bool? ipv6, tcp;
  bool saving = false;
  String? error;
  @override
  void initState() {
    super.initState();
    widget.bridge.call('GetConnectionPreferences').then((value) {
      if (mounted) {
        setState(() {
          ipv6 = value['prefer_ipv6'] == true;
          tcp = value['prefer_tcp'] == true;
        });
      }
    }).catchError((Object e) {
      if (mounted) setState(() => error = '$e');
    });
  }

  Future<void> save(bool nextIpv6, bool nextTcp) async {
    setState(() => saving = true);
    try {
      await widget.bridge.call('SaveConnectionPreferences',
          {'prefer_ipv6': nextIpv6, 'prefer_tcp': nextTcp});
      if (mounted) {
        setState(() {
          ipv6 = nextIpv6;
          tcp = nextTcp;
          error = null;
        });
      }
    } catch (e) {
      if (mounted) setState(() => error = '$e');
    } finally {
      if (mounted) setState(() => saving = false);
    }
  }

  @override
  Widget build(BuildContext context) => Scaffold(
      appBar: AppBar(title: const Text('连接设置')),
      body: ListView(children: [
        if (error != null)
          Padding(padding: const EdgeInsets.all(18), child: Text(error!)),
        if (ipv6 == null) const LinearProgressIndicator(),
        SwitchListTile(
            title: const Text('IPv6 优先'),
            subtitle: const Text('两端均支持 IPv6 时优先尝试'),
            value: ipv6 ?? false,
            onChanged: ipv6 == null || saving ? null : (v) => save(v, tcp!)),
        SwitchListTile(
            title: const Text('TCP 优先'),
            subtitle: const Text('优先尝试公网 TCP，失败后回退 UDP'),
            value: tcp ?? false,
            onChanged: tcp == null || saving ? null : (v) => save(ipv6!, v)),
        const Padding(
            padding: EdgeInsets.all(18), child: Text('自动保存，下一次发起连接时生效。')),
      ]));
}

class AccountPage extends StatefulWidget {
  const AccountPage(
      {super.key, required this.bridge, required this.onAuthenticated});
  final MobileBridge bridge;
  final Future<void> Function() onAuthenticated;
  @override
  State<AccountPage> createState() => _AccountPageState();
}

class _AccountPageState extends State<AccountPage> {
  final identifier = TextEditingController(), email = TextEditingController();
  final password = TextEditingController(), code = TextEditingController();
  final confirmPassword = TextEditingController(),
      invite = TextEditingController();
  final server = TextEditingController(text: 'https://cli.p2premote.top');
  String mode = 'login';
  bool busy = false;
  String? error;
  int remaining = 0;
  Timer? cooldown;
  @override
  void dispose() {
    cooldown?.cancel();
    for (final c in [
      identifier,
      email,
      password,
      code,
      server,
      confirmPassword,
      invite
    ]) {
      c.dispose();
    }
    super.dispose();
  }

  Future<void> perform(Future<void> Function() action) async {
    setState(() {
      busy = true;
      error = null;
    });
    try {
      await action();
    } catch (e) {
      if (mounted) setState(() => error = '$e'.replaceFirst('Exception: ', ''));
    } finally {
      if (mounted) setState(() => busy = false);
    }
  }

  @override
  Widget build(BuildContext context) => Scaffold(
      appBar: AppBar(title: const Text('p2pRemote')),
      body: Center(
          child: ConstrainedBox(
              constraints: const BoxConstraints(maxWidth: 480),
              child: ListView(
                  padding: const EdgeInsets.all(24),
                  shrinkWrap: true,
                  children: [
                    Text(
                        mode == 'login'
                            ? '登录'
                            : mode == 'register'
                                ? '注册账号'
                                : '找回密码',
                        style: Theme.of(context).textTheme.headlineMedium),
                    const SizedBox(height: 24),
                    if (mode != 'reset')
                      field(identifier, mode == 'login' ? '邮箱或用户名' : '用户名'),
                    if (mode != 'login')
                      field(email, '邮箱', keyboard: TextInputType.emailAddress),
                    field(password, mode == 'reset' ? '新密码' : '密码',
                        secret: true),
                    if (mode != 'login') ...[
                      field(confirmPassword, '确认密码', secret: true),
                      if (mode == 'register') field(invite, '邀请码（选填）'),
                      field(code, '邮箱验证码', keyboard: TextInputType.number),
                      TextButton(
                          onPressed: busy || remaining > 0
                              ? null
                              : () => perform(() async {
                                    await widget.bridge
                                        .call('SendVerificationCode', {
                                      'server_url': server.text.trim(),
                                      'email': email.text.trim(),
                                      'purpose': mode == 'register'
                                          ? 'register'
                                          : 'reset_password'
                                    });
                                    setState(() => remaining = 60);
                                    cooldown?.cancel();
                                    cooldown = Timer.periodic(
                                        const Duration(seconds: 1), (timer) {
                                      if (!mounted || remaining <= 1) {
                                        timer.cancel();
                                        if (mounted) {
                                          setState(() => remaining = 0);
                                        }
                                      } else {
                                        setState(() => remaining--);
                                      }
                                    });
                                  }),
                          child: Text(
                              remaining > 0 ? '$remaining 秒后可重发' : '发送验证码')),
                    ],
                    ExpansionTile(title: const Text('高级'), children: [
                      field(server, '服务器地址', keyboard: TextInputType.url)
                    ]),
                    if (error != null)
                      Padding(
                          padding: const EdgeInsets.symmetric(vertical: 12),
                          child: Text(error!,
                              style: const TextStyle(color: Colors.red))),
                    if (busy) const LinearProgressIndicator(),
                    const SizedBox(height: 12),
                    FilledButton(
                        onPressed: busy
                            ? null
                            : () => perform(() async {
                                  if (password.text.isEmpty ||
                                      (mode == 'login'
                                          ? identifier.text.trim().isEmpty
                                          : email.text.trim().isEmpty ||
                                              code.text.trim().isEmpty)) {
                                    throw Exception('请填写完整信息');
                                  }
                                  if (mode == 'register' &&
                                      identifier.text.trim().isEmpty) {
                                    throw Exception('请填写用户名');
                                  }
                                  if (mode != 'login') {
                                    if (password.text != confirmPassword.text) {
                                      throw Exception('两次输入密码不一致');
                                    }
                                    if (password.text.length < 6 ||
                                        !RegExp(r'[A-Za-z]')
                                            .hasMatch(password.text) ||
                                        !RegExp(r'[0-9]')
                                            .hasMatch(password.text)) {
                                      throw Exception('密码至少 6 位，且包含字母和数字');
                                    }
                                  }
                                  final data = {
                                    'server_url': server.text.trim(),
                                    'identifier': identifier.text.trim(),
                                    'username': identifier.text.trim(),
                                    'email': email.text.trim(),
                                    'password': password.text,
                                    'new_password': password.text,
                                    'verification_code': code.text.trim(),
                                    'invite_code': invite.text.trim()
                                  };
                                  await widget.bridge.call(
                                      mode == 'login'
                                          ? 'Login'
                                          : mode == 'register'
                                              ? 'RegisterByEmailCode'
                                              : 'ResetPasswordByEmailCode',
                                      data);
                                  if (mode == 'login') {
                                    await widget.onAuthenticated();
                                  } else if (mounted) {
                                    setState(() {
                                      mode = 'login';
                                      password.clear();
                                      code.clear();
                                    });
                                  }
                                }),
                        child: Text(mode == 'login'
                            ? '登录'
                            : mode == 'register'
                                ? '注册'
                                : '重置密码')),
                    Wrap(alignment: WrapAlignment.center, children: [
                      if (mode != 'login')
                        TextButton(
                            onPressed: busy
                                ? null
                                : () => setState(() {
                                      mode = 'login';
                                      error = null;
                                    }),
                            child: const Text('返回登录')),
                      if (mode == 'login') ...[
                        TextButton(
                            onPressed: busy
                                ? null
                                : () => setState(() {
                                      mode = 'register';
                                      error = null;
                                    }),
                            child: const Text('注册账号')),
                        TextButton(
                            onPressed: busy
                                ? null
                                : () => setState(() {
                                      mode = 'reset';
                                      error = null;
                                    }),
                            child: const Text('忘记密码')),
                      ]
                    ]),
                  ]))));
  Widget field(TextEditingController controller, String label,
          {bool secret = false, TextInputType? keyboard}) =>
      Padding(
          padding: const EdgeInsets.only(bottom: 16),
          child: TextField(
              controller: controller,
              enabled: !busy,
              obscureText: secret,
              keyboardType: keyboard,
              autocorrect: !secret,
              enableSuggestions: !secret,
              decoration: InputDecoration(labelText: label)));
}
