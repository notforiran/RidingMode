package com.ridingmode.app;

public final class RuntimePolicyTest {
    private RuntimePolicyTest() { }

    public static void main(String[] args) {
        assertTrue(RuntimePolicy.isDialablePhoneNumber("+49123456789"), "international phone");
        assertTrue(RuntimePolicy.isDialablePhoneNumber("123"), "minimum phone length");
        assertFalse(RuntimePolicy.isDialablePhoneNumber("12"), "too-short phone");
        assertFalse(RuntimePolicy.isDialablePhoneNumber("+49-123"), "non-normalized phone");
        assertFalse(RuntimePolicy.isDialablePhoneNumber("123456789012345678901"), "too-long phone");

        assertTrue(RuntimePolicy.isCommonEmergencyNumber("911"), "US emergency number");
        assertTrue(RuntimePolicy.isCommonEmergencyNumber("112"), "international emergency number");
        assertFalse(RuntimePolicy.isCommonEmergencyNumber("09121234567"), "ordinary phone is not emergency");

        assertTrue(RuntimePolicy.containsSensitiveCode("1234 is your login code"), "English suffix OTP");
        assertTrue(RuntimePolicy.containsSensitiveCode("Verification code: 1 2 3 4 5 6"), "spaced OTP");
        assertTrue(RuntimePolicy.containsSensitiveCode("Use 654321 to verify your account"), "verification verb");
        assertTrue(RuntimePolicy.containsSensitiveCode("Your login code is AB12CD"), "mixed login code");
        assertTrue(RuntimePolicy.containsSensitiveCode("2FA: 847291"), "2FA code");
        assertTrue(RuntimePolicy.containsSensitiveCode("TAN 552211"), "bank TAN code");
        assertTrue(RuntimePolicy.containsSensitiveCode("123"), "three-digit code-only notification");
        assertTrue(RuntimePolicy.containsSensitiveCode("123456"), "code-only notification");
        assertTrue(RuntimePolicy.containsSensitiveCode("1234567890"), "ten-digit code-only notification");
        assertTrue(RuntimePolicy.containsSensitiveCode("Messages says 123456"), "title plus code-only body");
        assertTrue(RuntimePolicy.containsSensitiveCode("کد ورود شما ۱۲۳۴۵۶ است"), "Persian OTP");
        assertTrue(RuntimePolicy.containsSensitiveCode("رمز: ١٢٣٤"), "Arabic-Indic OTP");
        assertTrue(RuntimePolicy.containsSensitiveCode("Verification code A1 B2 C3"), "spaced alphanumeric OTP");
        assertTrue(RuntimePolicy.containsSensitiveCode("Use A1/B2/C3 to sign in"), "slash-separated alphanumeric OTP");
        assertTrue(RuntimePolicy.containsSensitiveCode("Use code AB-CD-EF"), "all-letter uppercase security code");
        assertTrue(RuntimePolicy.containsSensitiveCode("Your code is ABCDEF"), "uppercase security code");
        assertTrue(RuntimePolicy.containsSensitiveCode("Su clave es 123456"), "Spanish OTP");
        assertTrue(RuntimePolicy.containsSensitiveCode("Votre mot de passe temporaire est 123456"), "French OTP");
        assertTrue(RuntimePolicy.containsSensitiveCode("验证码：123456"), "Chinese OTP");
        assertTrue(RuntimePolicy.containsSensitiveCode("確認コードは A B C D E F"), "Japanese separated code");
        assertTrue(RuntimePolicy.containsSensitiveCode("인증 코드 12-34-56"), "Korean OTP");
        assertTrue(RuntimePolicy.containsSensitiveCode("आपका ओटीपी 654321 है"), "Hindi OTP");
        assertTrue(RuntimePolicy.containsSensitiveCode("Your code is banana"), "lowercase code value must fail closed");
        assertTrue(RuntimePolicy.containsSensitiveCode("abcdef is your verification code"), "prefix lowercase code value");
        assertFalse(RuntimePolicy.containsSensitiveCode("Order 123456 has shipped"), "order number");
        assertFalse(RuntimePolicy.containsSensitiveCode("Order 123456"), "ordinary title and number");
        assertFalse(RuntimePolicy.containsSensitiveCode("Your balance is 1234 euros"), "ordinary amount");
        assertFalse(RuntimePolicy.containsSensitiveCode("Flight AB123 is boarding"), "flight number");
        assertFalse(RuntimePolicy.containsSensitiveCode("Room 1234 is ready"), "room number");
        assertFalse(RuntimePolicy.containsSensitiveCode("Date 12/07/2026"), "ordinary date");
        assertFalse(RuntimePolicy.containsSensitiveCode("Your password was changed"), "no secret token");

        assertEquals("ride off", RuntimePolicy.normalizeVoiceCommand("Hey, right off now"), "ride command normalization");
        assertEquals("call okay telecom", RuntimePolicy.normalizeVoiceCommand("Call Okay Telecom"), "contact filler word preserved");
        assertEquals("call alice", RuntimePolicy.normalizeVoiceCommand("Please call Alice"), "leading filler removed");
        assertEquals("pre track", RuntimePolicy.normalizeVoiceCommand("Prev-track"), "previous track normalization");
        assertEquals("notification off", RuntimePolicy.normalizeVoiceCommand("Notifications off"), "notification normalization");

        assertFalse(RuntimePolicy.isHighRiskVoiceCommand("call alice"),
                "contact lookup is staged and does not execute a call");
        assertTrue(RuntimePolicy.isHighRiskVoiceCommand("confirm call"),
                "call confirmation is high risk");
        assertTrue(RuntimePolicy.isHighRiskVoiceCommand("answer call"),
                "incoming answer is high risk");
        assertTrue(RuntimePolicy.isHighRiskVoiceCommand("decline call"),
                "incoming decline is high risk");
        assertFalse(RuntimePolicy.isHighRiskVoiceCommand("go ahead"),
                "unsupported confirmation phrase is rejected");
        assertFalse(RuntimePolicy.isHighRiskVoiceCommand("next song"),
                "media command is not high risk");

        assertTrue(RuntimePolicy.isValidRecognitionConfidence(0.0f),
                "zero confidence is valid metadata");
        assertTrue(RuntimePolicy.isValidRecognitionConfidence(0.55f),
                "ordinary confidence is valid metadata");
        assertTrue(RuntimePolicy.isValidRecognitionConfidence(1.0f),
                "maximum confidence is valid metadata");
        assertFalse(RuntimePolicy.isValidRecognitionConfidence(-1.0f),
                "missing-confidence sentinel is invalid metadata");
        assertFalse(RuntimePolicy.isValidRecognitionConfidence(Float.NaN),
                "NaN confidence is invalid metadata");
        assertFalse(RuntimePolicy.isValidRecognitionConfidence(1.1f),
                "out-of-range confidence is invalid metadata");

        assertTrue(RuntimePolicy.isAllowedWithoutConfidence(
                        "confirm call", true, false),
                "exact call confirmation works without optional confidence metadata");
        assertFalse(RuntimePolicy.isAllowedWithoutConfidence(
                        "confirm", true, false),
                "ambiguous call confirmation is rejected without confidence metadata");
        assertTrue(RuntimePolicy.isAllowedWithoutConfidence(
                        "answer call", false, true),
                "exact incoming answer works without optional confidence metadata");
        assertTrue(RuntimePolicy.isAllowedWithoutConfidence(
                        "decline call", false, true),
                "exact incoming decline works without optional confidence metadata");
        assertFalse(RuntimePolicy.isAllowedWithoutConfidence(
                        "answer", false, true),
                "short incoming answer is rejected without confidence metadata");

        assertTrue(RuntimePolicy.shouldBlockVoiceDial(true, "49123456789"),
                "platform emergency result blocks call");
        assertTrue(RuntimePolicy.shouldBlockVoiceDial(null, "49123456789"),
                "unknown emergency status fails closed");
        assertTrue(RuntimePolicy.shouldBlockVoiceDial(false, "112"),
                "common emergency number blocks call");
        assertFalse(RuntimePolicy.shouldBlockVoiceDial(false, "49123456789"),
                "known ordinary number may be called");

        assertTrue(RuntimePolicy.phoneNumbersMatchStrictly("+994501234567", "0501234567"),
                "international and local number");
        assertTrue(RuntimePolicy.phoneNumbersMatchStrictly("00441234567890", "+441234567890"),
                "00 and plus international formats");
        assertTrue(RuntimePolicy.phoneNumbersMatchStrictly("09121234567", "09121234567"),
                "exact local number");
        assertFalse(RuntimePolicy.phoneNumbersMatchStrictly("09121234567", "09341234567"),
                "same last seven digits must not match");
        assertFalse(RuntimePolicy.phoneNumbersMatchStrictly("1234567", "+991234567"),
                "short suffix must not match");
        assertFalse(RuntimePolicy.phoneNumbersMatchStrictly("+", "+"),
                "invalid dial strings must not match");

        assertTrue(RuntimePolicy.shouldStopInactiveControlRefresh(false, false),
                "inactive permission refresh must stop service");
        assertFalse(RuntimePolicy.shouldStopInactiveControlRefresh(true, false),
                "active permission refresh keeps service");
        assertFalse(RuntimePolicy.shouldStopInactiveControlRefresh(false, true),
                "stop speech owns service shutdown");

        assertFalse(RuntimePolicy.isActionableCallNotificationState(
                        false, true, true, true, true),
                "non-call notification cannot become call state");
        assertFalse(RuntimePolicy.isActionableCallNotificationState(
                        true, false, true, true, true),
                "call notification without a real control is rejected");
        assertFalse(RuntimePolicy.isActionableCallNotificationState(
                        true, true, false, false, false),
                "missed-call style notification is rejected");
        assertTrue(RuntimePolicy.isActionableCallNotificationState(
                        true, true, true, false, false),
                "CallStyle control establishes an active call notification");
        assertTrue(RuntimePolicy.isActionableCallNotificationState(
                        true, true, false, true, false),
                "ongoing legacy call notification is accepted");
        assertTrue(RuntimePolicy.isActionableCallNotificationState(
                        true, true, false, false, true),
                "full-screen incoming legacy call notification is accepted");

        assertEquals(300, RuntimePolicy.callNotificationPriority(true, true, false),
                "answerable incoming call outranks ongoing call");
        assertEquals(300, RuntimePolicy.callNotificationPriority(false, true, false),
                "decline-only VoIP notification is incoming");
        assertEquals(200, RuntimePolicy.callNotificationPriority(false, false, true),
                "ongoing call notification has lower priority");
        assertEquals(0, RuntimePolicy.callNotificationPriority(false, false, false),
                "notification without call controls has no priority");

        assertTrue(RuntimePolicy.isIncomingCallInteractionState(
                        false, false, false, false, true, false),
                "telephony ringing is an incoming interaction");
        assertTrue(RuntimePolicy.isIncomingCallInteractionState(
                        false, false, false, false, false, true),
                "answerable VoIP notification is an incoming interaction");
        assertFalse(RuntimePolicy.isIncomingCallInteractionState(
                        true, false, false, false, true, true),
                "OFFHOOK overrides stale incoming controls");
        assertFalse(RuntimePolicy.isIncomingCallInteractionState(
                        false, true, false, false, false, true),
                "VoIP communication audio overrides stale answer controls");
        assertFalse(RuntimePolicy.isIncomingCallInteractionState(
                        false, false, true, false, false, true),
                "latched call audio overrides stale answer controls");
        assertFalse(RuntimePolicy.isIncomingCallInteractionState(
                        false, false, false, true, false, true),
                "ongoing call notification overrides stale answer controls");

        assertFalse(RuntimePolicy.isExpired(1000L, 19000L, 18000L),
                "timeout boundary remains valid");
        assertTrue(RuntimePolicy.isExpired(1000L, 19001L, 18000L),
                "timeout after boundary");
        assertFalse(RuntimePolicy.isExpired(2000L, 1000L, 18000L),
                "monotonic clock anomaly does not expire");

        assertFalse(RuntimePolicy.hasElapsedDeadline(0L, 5000L),
                "unset engine deadline does not expire");
        assertFalse(RuntimePolicy.hasElapsedDeadline(5000L, 4999L),
                "engine deadline remains active before boundary");
        assertTrue(RuntimePolicy.hasElapsedDeadline(5000L, 5000L),
                "engine deadline expires at boundary");

        assertTrue(RuntimePolicy.isSelectionAvailable(0, 2), "first SIM selection");
        assertTrue(RuntimePolicy.isSelectionAvailable(1, 2), "second SIM selection");
        assertFalse(RuntimePolicy.isSelectionAvailable(2, 2), "out-of-range SIM selection");
        assertFalse(RuntimePolicy.isSelectionAvailable(null, 2), "missing SIM selection");

        assertTrue(RuntimePolicy.shouldRestoreMediaAfterCall(true, false, true),
                "restore media after completed call");
        assertFalse(RuntimePolicy.shouldRestoreMediaAfterCall(true, true, true),
                "do not restore while call audio remains active");
        assertFalse(RuntimePolicy.shouldRestoreMediaAfterCall(false, false, true),
                "do not restore without call transition");
        assertFalse(RuntimePolicy.shouldRestoreMediaAfterCall(true, false, false),
                "do not start media that was not playing");

        assertTrue(RuntimePolicy.matchesAnswerActionTitle("Answer"), "English answer action");
        assertTrue(RuntimePolicy.matchesAnswerActionTitle("Answer call"), "English answer-call action");
        assertTrue(RuntimePolicy.matchesAnswerActionTitle("پاسخ دادن"), "Persian answer action");
        assertTrue(RuntimePolicy.matchesAnswerActionTitle("الرد"), "Arabic answer action");
        assertFalse(RuntimePolicy.matchesAnswerActionTitle("رد"), "ambiguous bare Arabic/Persian action must not answer");
        assertTrue(RuntimePolicy.matchesDeclineActionTitle("Decline call"), "English decline-call action");
        assertTrue(RuntimePolicy.matchesDeclineActionTitle("رد تماس"), "Persian decline action");
        assertTrue(RuntimePolicy.matchesDeclineActionTitle("رفض المكالمة"), "Arabic decline action");
        assertTrue(RuntimePolicy.matchesEndActionTitle("End video call"), "English end-video-call action");
        assertTrue(RuntimePolicy.matchesEndActionTitle("پایان تماس"), "Persian end action");
        assertFalse(RuntimePolicy.matchesEndActionTitle("Answer"), "answer must not match end action");

        assertEquals("jose alvarez", RuntimePolicy.normalizeContactName(" José  Álvarez "), "contact normalization");
        assertEquals(1000, RuntimePolicy.contactNameScore("Alice Smith", "alice smith"), "exact contact match");
        assertEquals(940, RuntimePolicy.contactNameScore("Dr Alice Smith", "alice"), "token contact match");
        assertEquals(840, RuntimePolicy.contactNameScore("Alexander Smith", "alex"), "prefix contact match");
        assertEquals(0, RuntimePolicy.contactNameScore("Alice Smith", "bob"), "unrelated contact must not match");
        assertEquals(640, RuntimePolicy.contactNameScore("Malice Smith", "alice"), "substring-only contact score");
        assertTrue(RuntimePolicy.isSafeSingleContactMatch(840), "prefix match may auto-call");
        assertFalse(RuntimePolicy.isSafeSingleContactMatch(839), "weak match must require confirmation");
        assertFalse(RuntimePolicy.isSafeSingleContactMatch(640), "substring match must not auto-call");

        assertEquals(2500L, RuntimePolicy.speechWatchdogMillis(null), "null watchdog");
        assertEquals(2500L, RuntimePolicy.speechWatchdogMillis(""), "minimum watchdog");
        assertEquals(3400L, RuntimePolicy.speechWatchdogMillis("1234567890"), "scaled watchdog");
        assertEquals(25000L, RuntimePolicy.speechWatchdogMillis("x".repeat(1000)), "maximum watchdog");

        assertEquals(1000L, RuntimePolicy.recognitionBackoffMillis(1), "first recognition backoff");
        assertEquals(2000L, RuntimePolicy.recognitionBackoffMillis(2), "second recognition backoff");
        assertEquals(30000L, RuntimePolicy.recognitionBackoffMillis(6), "maximum recognition backoff");

        System.out.println("RuntimePolicyTest: PASS");
    }

    private static void assertTrue(boolean value, String label) {
        if (!value) throw new AssertionError("Expected true: " + label);
    }

    private static void assertFalse(boolean value, String label) {
        if (value) throw new AssertionError("Expected false: " + label);
    }

    private static void assertEquals(int expected, int actual, String label) {
        if (expected != actual) {
            throw new AssertionError(label + ": expected " + expected + ", got " + actual);
        }
    }

    private static void assertEquals(long expected, long actual, String label) {
        if (expected != actual) {
            throw new AssertionError(label + ": expected " + expected + ", got " + actual);
        }
    }

    private static void assertEquals(String expected, String actual, String label) {
        if (!expected.equals(actual)) {
            throw new AssertionError(label + ": expected " + expected + ", got " + actual);
        }
    }
}
