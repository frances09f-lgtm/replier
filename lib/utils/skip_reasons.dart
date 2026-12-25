/// Wording of the skips the native listener records when it deliberately does
/// nothing.
///
/// A skip is not a failure, and the one that means "AI replies are off" must not
/// read like a dead end: the Logs screen recognises it and offers the switch.
/// The text is shared with the Android side (SkipReasons.AI_OFF_MARKER), so both
/// sides agree on the wording.
class SkipReasons {
  static const String aiRepliesOff = 'AI replies are off';

  /// True for the skip that means "AI replies are switched off", so Logs can
  /// offer to turn them on instead of only printing the reason.
  static bool isAiRepliesOff(String reason) =>
      reason.toLowerCase().contains(aiRepliesOff.toLowerCase());
}
