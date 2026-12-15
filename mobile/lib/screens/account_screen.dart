import 'dart:async';
import 'package:flutter/material.dart';

import '../core/i18n/app_strings.dart';
import '../core/services/mobile_bridge.dart';
import '../core/theme/app_theme.dart';
import '../widgets/surface_card.dart';

enum _AccountMode { login, register, reset }

/// 账号登录、邮箱注册与找回密码页面。
class AccountScreen extends StatefulWidget {
  const AccountScreen({
    super.key,
    required this.bridge,
    required this.onAuthenticated,
  });

  final MobileBridge bridge;
  final Future<void> Function() onAuthenticated;

  @override
  State<AccountScreen> createState() => _AccountScreenState();
}

class _AccountScreenState extends State<AccountScreen> {
  final _identifierController = TextEditingController();
  final _emailController = TextEditingController();
  final _passwordController = TextEditingController();
  final _confirmPasswordController = TextEditingController();
  final _codeController = TextEditingController();
  final _inviteController = TextEditingController();
  final _serverController =
      TextEditingController(text: 'https://cli.p2premote.top');

  _AccountMode _mode = _AccountMode.login;
  bool _busy = false;
  bool _obscurePassword = true;
  bool _obscureConfirm = true;
  String? _error;
  String? _notice;
  int _remainingSeconds = 0;
  Timer? _cooldownTimer;

  @override
  void dispose() {
    _cooldownTimer?.cancel();
    _identifierController.dispose();
    _emailController.dispose();
    _passwordController.dispose();
    _confirmPasswordController.dispose();
    _codeController.dispose();
    _inviteController.dispose();
    _serverController.dispose();
    super.dispose();
  }

  Future<void> _perform(Future<void> Function() action) async {
    setState(() {
      _busy = true;
      _error = null;
      _notice = null;
    });
    try {
      await action();
    } catch (err) {
      if (mounted) {
        setState(() => _error = '$err'.replaceFirst('Exception: ', ''));
      }
    } finally {
      if (mounted) {
        setState(() => _busy = false);
      }
    }
  }

  void _switchMode(_AccountMode next) {
    setState(() {
      _mode = next;
      _error = null;
      _notice = null;
    });
  }

  Future<void> _sendVerificationCode(AppStrings strings) async {
    final email = _emailController.text.trim();
    if (email.isEmpty) {
      throw Exception(strings.errEmailRequired);
    }
    await widget.bridge.sendVerificationCode(
      serverUrl: _serverController.text.trim(),
      email: email,
      purpose: _mode == _AccountMode.register ? 'register' : 'reset_password',
    );
    if (!mounted) return;
    setState(() {
      _remainingSeconds = 60;
      _notice = strings.codeSentSuccess;
    });
    _cooldownTimer?.cancel();
    _cooldownTimer = Timer.periodic(const Duration(seconds: 1), (timer) {
      if (!mounted || _remainingSeconds <= 1) {
        timer.cancel();
        if (mounted) setState(() => _remainingSeconds = 0);
      } else {
        setState(() => _remainingSeconds--);
      }
    });
  }

  Future<void> _submit(AppStrings strings) async {
    final identifier = _identifierController.text.trim();
    final email = _emailController.text.trim();
    final password = _passwordController.text;
    final confirmPassword = _confirmPasswordController.text;
    final code = _codeController.text.trim();
    final invite = _inviteController.text.trim();
    final serverUrl = _serverController.text.trim();

    if (password.isEmpty ||
        (_mode == _AccountMode.login
            ? identifier.isEmpty
            : email.isEmpty || code.isEmpty)) {
      throw Exception(strings.errIncompleteFields);
    }
    if (_mode == _AccountMode.register && identifier.isEmpty) {
      throw Exception(strings.errUsernameRequired);
    }
    if (_mode != _AccountMode.login) {
      if (password != confirmPassword) {
        throw Exception(strings.errPasswordMismatch);
      }
      if (password.length < 6 ||
          !RegExp(r'[A-Za-z]').hasMatch(password) ||
          !RegExp(r'[0-9]').hasMatch(password)) {
        throw Exception(strings.errPasswordWeak);
      }
    }

    if (_mode == _AccountMode.login) {
      await widget.bridge.login(
        serverUrl: serverUrl,
        identifier: identifier,
        password: password,
      );
      await widget.onAuthenticated();
      return;
    }

    if (_mode == _AccountMode.register) {
      await widget.bridge.registerByEmail(
        serverUrl: serverUrl,
        username: identifier,
        email: email,
        password: password,
        verificationCode: code,
        inviteCode: invite,
      );
      if (mounted) {
        setState(() {
          _mode = _AccountMode.login;
          _identifierController.text = email;
          _passwordController.clear();
          _confirmPasswordController.clear();
          _codeController.clear();
          _notice = strings.registerSuccess;
        });
      }
      return;
    }

    await widget.bridge.resetPasswordByEmail(
      serverUrl: serverUrl,
      email: email,
      newPassword: password,
      verificationCode: code,
    );
    if (mounted) {
      setState(() {
        _mode = _AccountMode.login;
        _identifierController.text = email;
        _passwordController.clear();
        _confirmPasswordController.clear();
        _codeController.clear();
        _notice = strings.resetSuccess;
      });
    }
  }

  @override
  Widget build(BuildContext context) {
    final strings = AppStrings.of(context);
    final semantic = context.colors;

    final title = _mode == _AccountMode.login
        ? strings.loginTitle
        : _mode == _AccountMode.register
            ? strings.registerTitle
            : strings.resetTitle;

    final actionLabel = _mode == _AccountMode.login
        ? strings.signInAction
        : _mode == _AccountMode.register
            ? strings.registerAction
            : strings.resetAction;

    return Scaffold(
      body: SafeArea(
        child: Center(
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 460),
            child: ListView(
              padding: const EdgeInsets.symmetric(horizontal: 20, vertical: 28),
              children: [
                // 顶部品牌标识
                Row(
                  children: [
                    Container(
                      width: 48,
                      height: 48,
                      decoration: BoxDecoration(
                        color: semantic.brand,
                        borderRadius: BorderRadius.circular(14),
                      ),
                      child: const Icon(
                        Icons.hub_rounded,
                        color: Colors.white,
                        size: 26,
                      ),
                    ),
                    const SizedBox(width: 14),
                    Expanded(
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Text(
                            strings.appName,
                            style: TextStyle(
                              fontSize: 22,
                              fontWeight: FontWeight.w800,
                              color: semantic.textPrimary,
                            ),
                          ),
                          const SizedBox(height: 2),
                          Text(
                            strings.accountSubtitle,
                            style: TextStyle(
                              fontSize: 13,
                              color: semantic.textSecondary,
                            ),
                          ),
                        ],
                      ),
                    ),
                  ],
                ),
                const SizedBox(height: 24),
                SurfaceCard(
                  padding: const EdgeInsets.all(20),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.stretch,
                    children: [
                      Text(
                        title,
                        style: TextStyle(
                          fontSize: 20,
                          fontWeight: FontWeight.w700,
                          color: semantic.textPrimary,
                        ),
                      ),
                      const SizedBox(height: 18),
                      if (_mode != _AccountMode.reset)
                        _buildField(
                          controller: _identifierController,
                          label: _mode == _AccountMode.login
                              ? strings.identifierLabel
                              : strings.usernameLabel,
                          prefixIcon: Icons.person_outline_rounded,
                        ),
                      if (_mode != _AccountMode.login)
                        _buildField(
                          controller: _emailController,
                          label: strings.emailLabel,
                          prefixIcon: Icons.email_outlined,
                          keyboard: TextInputType.emailAddress,
                        ),
                      _buildField(
                        controller: _passwordController,
                        label: _mode == _AccountMode.reset
                            ? strings.newPasswordLabel
                            : strings.passwordLabel,
                        prefixIcon: Icons.lock_outline_rounded,
                        secret: true,
                        obscured: _obscurePassword,
                        onToggleObscure: () => setState(
                            () => _obscurePassword = !_obscurePassword),
                      ),
                      if (_mode != _AccountMode.login) ...[
                        _buildField(
                          controller: _confirmPasswordController,
                          label: strings.confirmPasswordLabel,
                          prefixIcon: Icons.lock_reset_rounded,
                          secret: true,
                          obscured: _obscureConfirm,
                          onToggleObscure: () => setState(
                              () => _obscureConfirm = !_obscureConfirm),
                        ),
                        if (_mode == _AccountMode.register)
                          _buildField(
                            controller: _inviteController,
                            label: strings.inviteCodeLabel,
                            prefixIcon: Icons.card_giftcard_rounded,
                          ),
                        Row(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            Expanded(
                              child: _buildField(
                                controller: _codeController,
                                label: strings.verificationCodeLabel,
                                prefixIcon: Icons.verified_user_outlined,
                                keyboard: TextInputType.number,
                              ),
                            ),
                            const SizedBox(width: 10),
                            SizedBox(
                              height: 52,
                              child: OutlinedButton(
                                onPressed: _busy || _remainingSeconds > 0
                                    ? null
                                    : () => _perform(
                                        () => _sendVerificationCode(strings)),
                                style: OutlinedButton.styleFrom(
                                  minimumSize: const Size(112, 52),
                                  padding: const EdgeInsets.symmetric(
                                      horizontal: 12),
                                ),
                                child: Text(
                                  _remainingSeconds > 0
                                      ? strings.resendAfter(_remainingSeconds)
                                      : strings.sendCode,
                                  style: const TextStyle(fontSize: 13),
                                ),
                              ),
                            ),
                          ],
                        ),
                      ],
                      Theme(
                        data: Theme.of(context)
                            .copyWith(dividerColor: Colors.transparent),
                        child: ExpansionTile(
                          tilePadding: EdgeInsets.zero,
                          childrenPadding: const EdgeInsets.only(top: 6),
                          title: Text(
                            strings.advancedOptions,
                            style: TextStyle(
                              fontSize: 13,
                              fontWeight: FontWeight.w600,
                              color: semantic.textSecondary,
                            ),
                          ),
                          children: [
                            _buildField(
                              controller: _serverController,
                              label: strings.serverUrlLabel,
                              prefixIcon: Icons.cloud_outlined,
                              keyboard: TextInputType.url,
                            ),
                          ],
                        ),
                      ),
                      if (_notice != null) ...[
                        const SizedBox(height: 8),
                        Container(
                          padding: const EdgeInsets.all(12),
                          decoration: BoxDecoration(
                            color: semantic.successSoft,
                            borderRadius: BorderRadius.circular(10),
                          ),
                          child: Text(
                            _notice!,
                            style: TextStyle(
                              fontSize: 13,
                              color: semantic.success,
                              fontWeight: FontWeight.w500,
                            ),
                          ),
                        ),
                      ],
                      if (_error != null) ...[
                        const SizedBox(height: 8),
                        Container(
                          padding: const EdgeInsets.all(12),
                          decoration: BoxDecoration(
                            color: semantic.dangerSoft,
                            borderRadius: BorderRadius.circular(10),
                          ),
                          child: Text(
                            _error!,
                            style: TextStyle(
                              fontSize: 13,
                              color: semantic.danger,
                              fontWeight: FontWeight.w500,
                            ),
                          ),
                        ),
                      ],
                      if (_busy) ...[
                        const SizedBox(height: 12),
                        const LinearProgressIndicator(),
                      ],
                      const SizedBox(height: 14),
                      FilledButton(
                        onPressed:
                            _busy ? null : () => _perform(() => _submit(strings)),
                        child: Text(actionLabel),
                      ),
                    ],
                  ),
                ),
                Wrap(
                  alignment: WrapAlignment.center,
                  spacing: 8,
                  children: [
                    if (_mode != _AccountMode.login)
                      TextButton(
                        onPressed: _busy
                            ? null
                            : () => _switchMode(_AccountMode.login),
                        child: Text(strings.backToLogin),
                      ),
                    if (_mode == _AccountMode.login) ...[
                      TextButton(
                        onPressed: _busy
                            ? null
                            : () => _switchMode(_AccountMode.register),
                        child: Text(strings.registerTitle),
                      ),
                      TextButton(
                        onPressed: _busy
                            ? null
                            : () => _switchMode(_AccountMode.reset),
                        child: Text(strings.forgotPassword),
                      ),
                    ],
                  ],
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }

  Widget _buildField({
    required TextEditingController controller,
    required String label,
    required IconData prefixIcon,
    bool secret = false,
    bool obscured = false,
    VoidCallback? onToggleObscure,
    TextInputType? keyboard,
  }) {
    return Padding(
      padding: const EdgeInsets.only(bottom: 14),
      child: TextField(
        controller: controller,
        enabled: !_busy,
        obscureText: secret && obscured,
        keyboardType: keyboard,
        autocorrect: !secret,
        enableSuggestions: !secret,
        decoration: InputDecoration(
          labelText: label,
          prefixIcon: Icon(prefixIcon, size: 20),
          suffixIcon: secret
              ? IconButton(
                  onPressed: onToggleObscure,
                  icon: Icon(
                    obscured
                        ? Icons.visibility_outlined
                        : Icons.visibility_off_outlined,
                    size: 20,
                  ),
                )
              : null,
        ),
      ),
    );
  }
}
