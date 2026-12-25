// Guard for the report "It replies to first msg only. Then shut off."
//
// The Logs entries showed "Skipped: no rule matched and AI replies are off".
// The app was doing what it was told - AI replies were switched off and no rule
// matched - but the entry read like a crash and gave him nothing to act on, so
// a working setting looked like a broken app. A skip for AI-off now says what
// happened in plain words, and the Logs card carries the switch that fixes it.
import 'dart:convert';
import 'dart:io';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:replier/core/constants.dart';
import 'package:replier/core/hive_config.dart';
import 'package:replier/repositories/log_repository.dart';
import 'package:replier/repositories/rule_repository.dart';
import 'package:replier/services/auto_reply_service.dart';
import 'package:replier/utils/skip_reasons.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  setUpAll(() async {
    final d = await Directory.systemTemp.createTemp('replier-ai-off');
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(
            const MethodChannel('plugins.flutter.io/path_provider'),
            (call) async => d.path);
    await HiveConfig.initialize();
  });

  test('the AI-off skip lands in Logs and is recognised as a skip', () async {
    const reason =
        'AI replies are off, so nothing was sent. No rule matched the message '
        'from WhatsApp. Turn AI Auto-Reply on in Settings.';
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(
            const MethodChannel(AppConstants.notificationChannel),
            (call) async {
      if (call.method == 'getPipelineEvents') {
        return [
          jsonEncode({
            'id': 'ai-off-1',
            'ts': DateTime.now().millisecondsSinceEpoch,
            'reason': reason,
          })
        ];
      }
      return null;
    });

    AutoReplyService(
      ruleRepository: RuleRepository(),
      logRepository: LogRepository(),
    ).initialize();
    await Future<void>.delayed(const Duration(milliseconds: 300));

    final stored =
        LogRepository().getAllLogs().firstWhere((l) => l.id == 'ai-off-1');
    // The wording that carries the action must survive sanitizing, or the Logs
    // card cannot offer the switch.
    expect(stored.failureReason, contains(SkipReasons.aiRepliesOff));
    expect(stored.failureReason, contains('Settings'));
    expect(SkipReasons.isAiRepliesOff(stored.failureReason), isTrue);
  });

  test('other skips and real failures are not read as the AI-off skip', () {
    expect(SkipReasons.isAiRepliesOff('Skipped: master switch is off'), isFalse);
    expect(SkipReasons.isAiRepliesOff('Model not downloaded'), isFalse);
    expect(SkipReasons.isAiRepliesOff('HTTP 401 from https://api.example.com'),
        isFalse);
    expect(SkipReasons.isAiRepliesOff(''), isFalse);
  });

  test('a queued reply reads as waiting, not as a skip or a failure', () async {
    const reason = 'Reply queued: this chat was just answered. Holding 2s, then '
        'replying to the newest message.';
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(
            const MethodChannel(AppConstants.notificationChannel),
            (call) async {
      if (call.method == 'getPipelineEvents') {
        return [
          jsonEncode({
            'id': 'queued-1',
            'ts': DateTime.now().millisecondsSinceEpoch,
            'reason': reason,
          })
        ];
      }
      return null;
    });

    AutoReplyService(
      ruleRepository: RuleRepository(),
      logRepository: LogRepository(),
    ).initialize();
    await Future<void>.delayed(const Duration(milliseconds: 300));

    final stored =
        LogRepository().getAllLogs().firstWhere((l) => l.id == 'queued-1');
    expect(stored.failureReason, contains(SkipReasons.replyQueued));
    expect(SkipReasons.isReplyQueued(stored.failureReason), isTrue);
    // It must not be mistaken for the AI-off switch or for a hard failure.
    expect(SkipReasons.isAiRepliesOff(stored.failureReason), isFalse);
  });
}
