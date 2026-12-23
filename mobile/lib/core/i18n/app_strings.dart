import 'package:flutter/material.dart';

/// 支持的界面语言模式。
enum AppLanguage {
  system,
  zh,
  en,
}

/// 在 Widget 树中提供当前语言文案的 InheritedWidget。
class AppStringsScope extends InheritedWidget {
  const AppStringsScope({
    super.key,
    required this.strings,
    required super.child,
  });

  final AppStrings strings;

  @override
  bool updateShouldNotify(covariant AppStringsScope oldWidget) =>
      oldWidget.strings.isEnglish != strings.isEnglish;
}

/// 手机端轻量化中英文文案表，避免引入复杂代码生成依赖。
class AppStrings {
  const AppStrings(this.isEnglish);
  String get settingsTitle => isEnglish ? 'Settings' : '设置';
  String get settingsSubtitle => isEnglish ? 'Devices and connection preferences' : '设备管理与连接偏好';
  String get sessionsTitle => isEnglish ? 'Manage signed-in devices' : '登录设备管理';
  String get sessionsHere => isEnglish ? 'Current session' : '当前登录';
  String get sessionsOther => isEnglish ? 'Sign out all other devices' : '退出其他所有设备';
  String get sessionsOne => isEnglish ? 'Sign out this session and disconnect its remote connections?' : '退出该登录并断开相关远程连接？';
  String get sessionsAll => isEnglish ? 'Keep only this session and disconnect all other sessions?' : '仅保留当前登录，退出其他所有设备并断开相关远程连接？';
  String get sessionsTime => isEnglish ? 'Signed in' : '登录时间';
  String get sessionsFail => isEnglish ? 'Could not update sessions. Try again.' : '无法更新登录设备，请重试';
  String get sessionsUnknown => isEnglish ? 'Unnamed device' : '未命名设备';

  final bool isEnglish;

  static AppStrings of(BuildContext context) {
    final scope = context.dependOnInheritedWidgetOfExactType<AppStringsScope>();
    if (scope != null) return scope.strings;
    return const AppStrings(false);
  }

  // 通用
  String get appName => 'p2pRemote';
  String get ok => isEnglish ? 'Confirm' : '确定';
  String get cancel => isEnglish ? 'Cancel' : '取消';
  String get close => isEnglish ? 'Close' : '关闭';
  String get save => isEnglish ? 'Save' : '保存';
  String get later => isEnglish ? 'Later' : '稍后';
  String get copied => isEnglish ? 'Copied to clipboard' : '已复制到剪贴板';
  String get refresh => isEnglish ? 'Refresh' : '刷新';
  String get retry => isEnglish ? 'Retry' : '重试';

  // 底部导航
  String get tabConnect => isEnglish ? 'Connect' : '连接';
  String get tabDevices => isEnglish ? 'Devices' : '设备';
  String get tabProfile => isEnglish ? 'Profile' : '我的';

  // 强制更新与版本提示
  String get updateRequiredTitle => isEnglish ? 'Update Required' : '需要更新';
  String updateRequiredHint(String minVersion) => isEnglish
      ? 'Please upgrade to version $minVersion or later to continue using p2pRemote.'
      : '请升级到 $minVersion 或更新版本后继续使用。';
  String get goDownload => isEnglish ? 'Download Update' : '前往下载';
  String newVersionFound(String version) =>
      isEnglish ? 'New version $version available' : '发现新版本 $version';
  String get download => isEnglish ? 'Download' : '下载';
  String get alreadyLatest => isEnglish ? 'You are on the latest version' : '当前已是最新版本';

  // 账号页
  String get loginTitle => isEnglish ? 'Sign In' : '登录';
  String get registerTitle => isEnglish ? 'Create Account' : '注册账号';
  String get resetTitle => isEnglish ? 'Reset Password' : '找回密码';
  String get accountSubtitle => isEnglish
      ? 'Direct P2P encrypted access to your desktop devices'
      : '端到端加密直连，随时访问你的桌面设备';
  String get identifierLabel => isEnglish ? 'Email or Username' : '邮箱或用户名';
  String get usernameLabel => isEnglish ? 'Username' : '用户名';
  String get emailLabel => isEnglish ? 'Email' : '邮箱';
  String get passwordLabel => isEnglish ? 'Password' : '密码';
  String get newPasswordLabel => isEnglish ? 'New Password' : '新密码';
  String get confirmPasswordLabel => isEnglish ? 'Confirm Password' : '确认密码';
  String get inviteCodeLabel => isEnglish ? 'Invite Code (Optional)' : '邀请码（选填）';
  String get verificationCodeLabel => isEnglish ? 'Email Verification Code' : '邮箱验证码';
  String get sendCode => isEnglish ? 'Send Code' : '发送验证码';
  String resendAfter(int seconds) =>
      isEnglish ? 'Resend in ${seconds}s' : '$seconds 秒后可重发';
  String get advancedOptions => isEnglish ? 'Advanced' : '高级';
  String get serverUrlLabel => isEnglish ? 'Server URL' : '服务器地址';
  String get signInAction => isEnglish ? 'Sign In' : '登录';
  String get registerAction => isEnglish ? 'Register' : '注册';
  String get resetAction => isEnglish ? 'Reset Password' : '重置密码';
  String get backToLogin => isEnglish ? 'Back to Sign In' : '返回登录';
  String get forgotPassword => isEnglish ? 'Forgot Password' : '忘记密码';
  String get errIncompleteFields =>
      isEnglish ? 'Please complete all required fields' : '请填写完整信息';
  String get errUsernameRequired =>
      isEnglish ? 'Please enter a username' : '请填写用户名';
  String get errEmailRequired =>
      isEnglish ? 'Please enter an email address' : '请先填写邮箱地址';
  String get errPasswordMismatch =>
      isEnglish ? 'Passwords do not match' : '两次输入密码不一致';
  String get errPasswordWeak => isEnglish
      ? 'Password must be at least 6 characters with letters and numbers'
      : '密码至少 6 位，且包含字母和数字';
  String get codeSentSuccess =>
      isEnglish ? 'Verification code sent' : '验证码已发送，请注意查收';
  String get registerSuccess =>
      isEnglish ? 'Account created. Please sign in.' : '注册成功，请登录';
  String get resetSuccess =>
      isEnglish ? 'Password reset. Please sign in.' : '密码已重置，请使用新密码登录';

  // 连接页
  String get targetDevice => isEnglish ? 'Target Device' : '连接目标';
  String get selectDeviceTitle => isEnglish ? 'Select a device' : '选择一台设备';
  String get selectDeviceHint =>
      isEnglish ? 'Choose a desktop device in the Devices tab' : '先在设备页选择连接目标';
  String get changeTarget => isEnglish ? 'Change' : '切换';
  String get statusIdle => isEnglish ? 'Not Connected' : '尚未连接';
  String get statusConnecting => isEnglish ? 'Establishing Tunnel' : '正在建立或恢复连接';
  String get statusWaitingApproval =>
      isEnglish ? 'Waiting for Peer Approval' : '等待对端批准连接';
  String get statusDegraded => isEnglish ? 'Reconnecting Tunnel' : '连接波动，正在恢复';
  String get statusConnected => isEnglish ? 'Connected' : '已连接';
  String get statusStopping => isEnglish ? 'Disconnecting' : '正在断开连接';
  String get statusFailed => isEnglish ? 'Connection Failed' : '连接失败';
  String get connectAction => isEnglish ? 'Connect' : '建立连接';
  String get disconnectAction => isEnglish ? 'Disconnect' : '断开连接';
  String get cancelConnectAction => isEnglish ? 'Cancel' : '取消连接';
  String get cancelRecoveryAction => isEnglish ? 'Cancel Recovery' : '取消恢复';
  String get disconnectingAction => isEnglish ? 'Disconnecting…' : '正在断开';
  String get peerVirtualIp => isEnglish ? 'Peer Virtual IP' : '对端虚拟 IP';
  String get localVirtualIp => isEnglish ? 'Local Virtual IP' : '本机虚拟 IP';
  String get rdpAddress => isEnglish ? 'Remote Desktop (RDP)' : '远程桌面地址';
  String get vncAddress => isEnglish ? 'VNC Address' : 'VNC 地址';
  String get exposedLan => isEnglish ? 'Shared LAN Subnets' : '可访问网段';
  String get latency => isEnglish ? 'Latency' : '延迟';
  String get protocol => isEnglish ? 'Transport' : '传输协议';
  String get duration => isEnglish ? 'Duration' : '连接时长';
  String get downloadTraffic => isEnglish ? 'Download' : '下载';
  String get uploadTraffic => isEnglish ? 'Upload' : '上传';
  String get testSpeedAction => isEnglish ? 'Test Speed' : '测试连接速度';
  String get testingSpeed => isEnglish ? 'Testing speed…' : '正在测速…';
  String speedFailed(String msg) =>
      isEnglish ? 'Speed test failed: $msg' : '测速失败：$msg';
  String get speedDownload => isEnglish ? 'Download' : '下载';
  String get speedUpload => isEnglish ? 'Upload' : '上传';
  String get iosSimulatorUnsupported => isEnglish
      ? 'iOS Simulator does not support VPN tunnels. Please test on an iPhone or iPad.'
      : 'iOS 模拟器不支持 VPN 隧道，请使用 iPhone 或 iPad 测试连接。';
  String get tcpRetryHint => isEnglish
      ? 'UDP traversal failed. Try enabling TCP Preferred in Connection Settings.'
      : 'UDP 打洞受限，建议在连接设置中开启「TCP 优先」后重试。';
  String get symmetricNatHint => isEnglish
      ? 'Symmetric NAT detected. Switching network or enabling TCP Preferred may help.'
      : '检测到对称型 NAT，建议切换网络或开启「TCP 优先」。';
  String get openSettings => isEnglish ? 'Open Settings' : '前往设置';

  // 设备页
  String deviceSummary(int total, int online) =>
      isEnglish ? '$total devices · $online online' : '共 $total 台 · $online 台在线';
  String get presenceSyncing => isEnglish ? 'Syncing' : '正在同步状态';
  String get searchDevicesHint =>
      isEnglish ? 'Search device name or alias' : '搜索设备名、别名或系统';
  String get onlineOnly => isEnglish ? 'Online only' : '仅看在线';
  String get noDevices => isEnglish ? 'No devices found' : '暂无设备';
  String get noMatchingDevices =>
      isEnglish ? 'No matching devices' : '没有符合条件的设备';
  String get thisDevice => isEnglish ? 'This Device' : '本机';
  String get myDevices => isEnglish ? 'My Devices' : '我的设备';
  String get online => isEnglish ? 'Online' : '在线';
  String get offline => isEnglish ? 'Offline' : '离线';
  String get connectedShort => isEnglish ? 'Connected' : '已连接';
  String get mobileOnlyTag => isEnglish ? 'Initiator' : '仅主控';
  String get mobileInitiatorOnly =>
      isEnglish ? 'Mobile devices initiate connections only' : '手机端仅支持主动发起连接';
  String get deviceDetails => isEnglish ? 'Details' : '设备详情';
  String get wakeDevice => isEnglish ? 'Wake' : '唤醒设备';
  String get wakeSent => isEnglish ? 'Wake-on-LAN packet sent' : '唤醒包已发送';
  String wakeFailed(String reason) =>
      isEnglish ? 'Wake failed: $reason' : '唤醒失败：$reason';
  String get systemVersion => isEnglish ? 'OS Version' : '系统版本';
  String get clientVersion => isEnglish ? 'Client Version' : '客户端版本';
  String get lanIp => isEnglish ? 'LAN IP' : '局域网 IP';
  String get publicIp => isEnglish ? 'Public IP' : '公网 IP';
  String get remoteAccess => isEnglish ? 'Remote Access' : '远程访问';
  String get deviceUuid => isEnglish ? 'Device UUID' : '设备 UUID';
  String get unnamedDevice => isEnglish ? 'Unnamed Device' : '未命名设备';

  // 我的页
  String get memberPro => isEnglish ? 'Pro Member' : '专业版会员';
  String get memberTrial => isEnglish ? 'Trial' : '试用中';
  String get memberFree => isEnglish ? 'Free Plan' : '免费版';
  String get memberExpire => isEnglish ? 'Membership expires' : '会员到期';
  String get trialExpire => isEnglish ? 'Trial expires' : '试用到期';
  String trialDaysLeft(int days) =>
      isEnglish ? '$days days left in trial' : '试用剩余 $days 天';
  String get editDeviceAlias => isEnglish ? 'Edit Device Alias' : '修改本机别名';
  String get deviceAliasTitle => isEnglish ? 'Device Alias' : '本机别名';
  String get deviceAliasHint =>
      isEnglish ? 'Leave blank to use default name' : '留空则使用默认设备名称';
  String get aliasUpdated => isEnglish ? 'Device alias updated' : '本机别名已更新';
  String get sectionPreferences => isEnglish ? 'Preferences' : '偏好设置';
  String get sectionDiagnostics => isEnglish ? 'Diagnostics & About' : '诊断与关于';
  String get enableNotifications =>
      isEnglish ? 'Enable Background Notifications' : '开启后台连接通知';
  String get enableNotificationsSub => isEnglish
      ? 'Keep tunnel status visible while running in background'
      : '建议开启，以便后台保持连接状态可见';
  String get connectionSettings => isEnglish ? 'Connection Settings' : '连接设置';
  String get connectionSettingsSub =>
      isEnglish ? 'IPv6 & TCP traversal priority' : 'IPv6 优先、TCP 优先';
  String get appearance => isEnglish ? 'Appearance' : '外观主题';
  String get themeSystem => isEnglish ? 'System' : '跟随系统';
  String get themeLight => isEnglish ? 'Light' : '浅色';
  String get themeDark => isEnglish ? 'Dark' : '深色';
  String get language => isEnglish ? 'Language' : '界面语言';
  String get langSystem => isEnglish ? 'System' : '跟随系统';
  String get shareDiagLog => isEnglish ? 'Share Diagnostic Logs' : '分享诊断日志';
  String get clearDiagLog => isEnglish ? 'Clear Diagnostic Logs' : '清空诊断日志';
  String get clearDiagLogConfirm =>
      isEnglish ? 'Clear all diagnostic logs?' : '清空全部诊断日志？';
  String get diagLogCleared => isEnglish ? 'Diagnostic logs cleared' : '诊断日志已清空';
  String get checkUpdate => isEnglish ? 'Check for Updates' : '检查更新';
  String get logoutAction => isEnglish ? 'Sign Out' : '退出登录';
  String get logoutConfirm => isEnglish
      ? 'Disconnect active tunnel and sign out?'
      : '断开连接并退出登录？';

  // 连接设置页
  String get preferIpv6 => isEnglish ? 'IPv6 Preferred' : 'IPv6 优先';
  String get preferIpv6Sub => isEnglish
      ? 'Prefer IPv6 when both peers support it'
      : '两端均支持 IPv6 时优先尝试';
  String get preferTcp => isEnglish ? 'TCP Preferred' : 'TCP 优先';
  String get preferTcpSub => isEnglish
      ? 'Try public TCP first and fall back to UDP on failure'
      : '优先尝试公网 TCP，失败后回退 UDP';
  String get settingsAutoSaveHint => isEnglish
      ? 'Saved automatically. Takes effect on the next connection attempt.'
      : '自动保存，下一次发起连接时生效。';
}
