/// Wording of the native listener's skips and holds, the entries that are not
/// failures.
///
/// A skip means the app deliberately did nothing; a hold means a reply is
/// waiting for the minimum gap. Both must read as what they are in Logs, and the
/// AI-off one carries the switch that fixes it. The text is shared with the
/// Android side (SkipReasons.kt), so both sides agree on the wording.
class SkipReasons {
  static const String aiRepliesOff = 'AI replies are off';
  static const String replyQueued = 'Reply queued';

  /// True for the skip that means "AI replies are switched off", so Logs can
  /// offer to turn them on instead of only printing the reason.
  static bool isAiRepliesOff(String reason) =>
      reason.toLowerCase().contains(aiRepliesOff.toLowerCase());

  /// True for a reply held back by the minimum gap, which is waiting rather than
  /// failed.
  static bool isReplyQueued(String reason) =>
      reason.toLowerCase().startsWith(replyQueued.toLowerCase());
}
