package com.ridingmode.app;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class RuntimePolicy {
    private static final Pattern DIALABLE_PHONE_PATTERN = Pattern.compile("\\+?[0-9]{3,20}");
    private static final Pattern COMMON_EMERGENCY_PATTERN = Pattern.compile(
            "^(?:000|08|110|112|118|119|911|999)$");

    private static final Pattern SECURITY_KEYWORD_PATTERN = Pattern.compile(
            "(?iuU)(?:"
                    + "otp|2fa|mfa|tan|one[ -]?time|two[ -]?factor|verification|verify|verified|"
                    + "confirm|confirmation|security|authentication|authorization|authorisation|"
                    + "login|sign[ -]?in|passcode|password|pin|code|activate|activation|token|"
                    + "clave|c[oó]digo|verificaci[oó]n|contrase[nñ]a|acceso|"
                    + "mot[ -]?de[ -]?passe|v[eé]rification|connexion|"
                    + "passwort|best[aä]tigung|anmeldung|"
                    + "codice|verifica|password|accesso|"
                    + "c[oó]digo|verifica[cç][aã]o|senha|acesso|"
                    + "kod|[sş]ifre|do[gğ]rulama|giri[sş]|"
                    + "код|пароль|подтвержден(?:ие|ия)|вход|"
                    + "كود|رمز|تحقق|تأكيد|تسجيل[ -]?الدخول|"
                    + "کد|رمز|تایید|تأیید|ورود|امنیت|فعال|فعال[‌ -]?سازی|"
                    + "كود|تحقق|تأكيد|"
                    + "验证码|驗證碼|验证|驗證|密码|密碼|登录|登入|"
                    + "確認コード|認証コード|認証|パスコード|ログイン|"
                    + "인증 ?코드|인증|비밀번호|로그인|"
                    + "ओटीपी|सत्यापन ?कोड|सत्यापन|पासकोड|पासवर्ड|लॉगिन"
                    + ")");

    private static final Pattern SECURITY_ACTION_PATTERN = Pattern.compile(
            "(?iuU)(?:use|enter|type|input|provide|submit|sign[ -]?in|log[ -]?in|"
                    + "utilice|ingrese|introduzca|"
                    + "utilisez|entrez|saisissez|"
                    + "verwenden|eingeben|"
                    + "usa|inserisci|"
                    + "use|insira|"
                    + "kullan|gir|"
                    + "введите|используйте|"
                    + "استخدم|أدخل|ادخل|"
                    + "استفاده|وارد)");

    private static final Pattern CODE_CANDIDATE_PATTERN = Pattern.compile(
            "(?iuU)(?<![\\p{L}\\p{Nd}])"
                    + "(?:[\\p{L}\\p{Nd}](?:[\\s\\-_/.:]*)){3,12}"
                    + "(?![\\p{L}\\p{Nd}])");

    private static final Pattern ALL_CAPS_SECURITY_CODE_PATTERN = Pattern.compile(
            "(?U)(?<![\\p{L}\\p{Nd}])(?:[A-Z](?:[\\s\\-_/.:]*)){4,12}(?![\\p{L}\\p{Nd}])");

    private static final Pattern SEPARATED_LETTER_CODE_PATTERN = Pattern.compile(
            "(?iuU)(?<![\\p{L}\\p{Nd}])(?:[\\p{L}][\\s\\-_/.:]+){3,11}[\\p{L}](?![\\p{L}\\p{Nd}])");

    private static final Pattern SECURITY_VALUE_AFTER_KEYWORD_PATTERN = Pattern.compile(
            "(?iuU)(?:otp|2fa|mfa|tan|verification[ -]?code|security[ -]?code|login[ -]?code|activation[ -]?code|confirmation[ -]?code|passcode|password|pin|code|token|clave|c[oó]digo|"
                    + "mot[ -]?de[ -]?passe|passwort|codice|senha|[sş]ifre|код|пароль|كود|رمز|کد|"
                    + "验证码|驗證碼|密码|密碼|確認コード|認証コード|パスコード|인증 ?코드|비밀번호|"
                    + "ओटीपी|सत्यापन ?कोड|पासकोड)"
                    + "\\s*(?:(?:is|es|est|ist|e|è|هو|هي|است|هست)|[:：=\\-])\\s*"
                    + "([\\p{L}\\p{Nd}](?:[\\s\\-_/.:]*[\\p{L}\\p{Nd}]){3,11})"
    );

    private static final Pattern SECURITY_VALUE_BEFORE_KEYWORD_PATTERN = Pattern.compile(
            "(?iuU)(?<![\\p{L}\\p{Nd}])"
                    + "([\\p{L}\\p{Nd}](?:[\\s\\-_/.:]*[\\p{L}\\p{Nd}]){3,11})"
                    + "\\s*(?:(?:is|es|est|ist|e|è|هو|هي|است|هست)\\s+)"
                    + "(?:your\\s+|the\\s+|su\\s+|votre\\s+|ihr\\s+|tuo\\s+|seu\\s+|"
                    + "您的|你的|あなたの|귀하의|आपका\\s+)?"
                    + "(?:otp|2fa|mfa|tan|verification[ -]?code|security[ -]?code|login[ -]?code|activation[ -]?code|confirmation[ -]?code|passcode|password|pin|code|token|clave|c[oó]digo|"
                    + "mot[ -]?de[ -]?passe|passwort|codice|senha|[sş]ifre|код|пароль|كود|رمز|کد|"
                    + "验证码|驗證碼|密码|密碼|確認コード|認証コード|パスコード|인증 ?코드|비밀번호|"
                    + "ओटीपी|सत्यापन ?कोड|पासकोड)"
    );

    private static final Pattern STANDALONE_CODE_CONTAINER = Pattern.compile(
            "(?iuU)^(?:[\\p{L} ._'-]{1,40}\\s+says\\s+)?"
                    + "(?:[\\p{L}\\p{Nd}](?:[\\s\\-_/.:]*)){3,12}[.!]?$"
    );

    private static final Pattern ORDINARY_NUMBER_CONTEXT = Pattern.compile(
            "(?iuU)(?:order|shipment|tracking|invoice|receipt|balance|amount|price|total|"
                    + "euro|euros|dollar|dollars|usd|eur|gbp|rial|rials|"
                    + "flight|booking|reservation|room|date|time|appointment|gate|seat|ticket|train|bus|"
                    + "تومان|ریال|سفارش|مرسوله|موجودی|پرواز|رزرو|اتاق|تاریخ|زمان|بلیط)");

    private RuntimePolicy() { }

    static String normalizeVoiceCommand(String raw) {
        if (raw == null) return "";
        String command = raw.toLowerCase(Locale.US).trim();
        command = command.replaceAll("[^a-z0-9+ ]", " ").replaceAll("\\s+", " ").trim();
        command = command.replaceFirst("^(?:(?:please|hey|ok|okay)\\s+)+", "").trim();
        if (command.startsWith("call ")) return command;
        command = command.replaceFirst("(?:\\s+(?:please|now))+$", "").trim();

        switch (command) {
            case "right off":
            case "right of":
            case "ride of":
            case "rider off":
            case "rider of":
            case "riding off":
            case "riding of":
            case "rideof":
            case "rightof":
            case "reed off":
            case "read off":
            case "write off":
            case "write of":
            case "night off":
            case "bike off":
                return "ride off";
            case "play songs":
            case "play the music":
            case "play my music":
            case "resume song":
            case "start song":
                return "play song";
            case "resume music":
            case "start music":
                return "play music";
            case "next songs":
            case "next music":
                return "next song";
            case "free song":
            case "prev song":
                return "pre song";
            case "prev music":
                return "pre music";
            case "prev track":
                return "pre track";
            case "notification of":
            case "notifications off":
                return "notification off";
            case "notification on on":
            case "notifications on":
                return "notification on";
            case "notify off":
                return "notif off";
            case "notify on":
                return "notif on";
            default:
                return command;
        }
    }

    static boolean isDialablePhoneNumber(String normalizedNumber) {
        return normalizedNumber != null && DIALABLE_PHONE_PATTERN.matcher(normalizedNumber).matches();
    }

    static boolean isCommonEmergencyNumber(String normalizedNumber) {
        if (normalizedNumber == null) return false;
        return COMMON_EMERGENCY_PATTERN.matcher(normalizedNumber.replace("+", "")).matches();
    }

    static boolean isHighRiskVoiceCommand(String normalizedCommand) {
        if (normalizedCommand == null) return false;
        return normalizedCommand.equals("answer")
                || normalizedCommand.equals("accept")
                || normalizedCommand.equals("answer call")
                || normalizedCommand.equals("accept call")
                || normalizedCommand.equals("decline call")
                || normalizedCommand.equals("reject call")
                || normalizedCommand.equals("confirm")
                || normalizedCommand.equals("confirm call")
                || normalizedCommand.equals("yes call")
                || normalizedCommand.equals("call now");
    }

    static boolean isValidRecognitionConfidence(float confidence) {
        return !Float.isNaN(confidence)
                && !Float.isInfinite(confidence)
                && confidence >= 0.0f
                && confidence <= 1.0f;
    }

    static boolean isAllowedWithoutConfidence(String normalizedCommand,
                                               boolean awaitingCallConfirmation,
                                               boolean incomingCall) {
        if (normalizedCommand == null) return false;
        if (awaitingCallConfirmation) return normalizedCommand.equals("confirm call");
        if (incomingCall) {
            return normalizedCommand.equals("answer call")
                    || normalizedCommand.equals("decline call");
        }
        return false;
    }

    static boolean shouldBlockVoiceDial(Boolean systemEmergencyResult, String normalizedNumber) {
        if (isCommonEmergencyNumber(normalizedNumber)) return true;
        // A null result means the platform could not establish emergency status.
        // Voice dialing must fail closed because the user can still dial manually.
        return systemEmergencyResult == null || systemEmergencyResult;
    }

    static boolean phoneNumbersMatchStrictly(String left, String right) {
        String normalizedLeft = normalizeDialCandidate(left);
        String normalizedRight = normalizeDialCandidate(right);
        if (!isDialablePhoneNumber(normalizedLeft)
                || !isDialablePhoneNumber(normalizedRight)) return false;
        if (normalizedLeft.equals(normalizedRight)) return true;

        boolean leftInternational = normalizedLeft.startsWith("+");
        boolean rightInternational = normalizedRight.startsWith("+");
        String leftDigits = normalizedLeft.replaceAll("[^0-9]", "");
        String rightDigits = normalizedRight.replaceAll("[^0-9]", "");
        if (leftDigits.equals(rightDigits)) return true;

        // Never use a generic seven-digit suffix match. A non-exact match is
        // accepted only for one international and one sufficiently long local
        // representation with a plausible 1-3 digit country-code prefix.
        if (leftInternational == rightInternational) return false;
        String internationalDigits = leftInternational ? leftDigits : rightDigits;
        String localDigits = leftInternational ? rightDigits : leftDigits;
        if (localDigits.length() < 9) return false;
        String nationalCore = localDigits.startsWith("0") && localDigits.length() >= 10
                ? localDigits.substring(1)
                : localDigits;
        if (nationalCore.length() < 9 || !internationalDigits.endsWith(nationalCore)) return false;
        int countryCodeLength = internationalDigits.length() - nationalCore.length();
        return countryCodeLength >= 1 && countryCodeLength <= 3;
    }

    private static String normalizeDialCandidate(String value) {
        if (value == null) return "";
        String compact = value.trim().replaceAll("[^+0-9]", "");
        if (compact.startsWith("00")) compact = "+" + compact.substring(2);
        if (compact.indexOf('+', 1) >= 0) return "";
        return compact;
    }

    static boolean isActionableCallNotificationState(boolean callCategory,
                                                     boolean hasControl,
                                                     boolean hasCallStyleControl,
                                                     boolean ongoing,
                                                     boolean fullScreen) {
        return callCategory
                && hasControl
                && (hasCallStyleControl || ongoing || fullScreen);
    }

    static int callNotificationPriority(boolean hasAnswer, boolean hasDecline, boolean hasEnd) {
        // Incoming controls always outrank an ongoing-call control. Some VoIP apps
        // expose only Decline for an incoming call, so decline-without-end is incoming.
        if (hasAnswer || (hasDecline && !hasEnd)) return 300;
        if (hasEnd) return 200;
        return 0;
    }

    static boolean isIncomingCallInteractionState(boolean telephonyOffhook,
                                                  boolean callAudioActive,
                                                  boolean callAudioWasActive,
                                                  boolean ongoingNotification,
                                                  boolean telephonyRinging,
                                                  boolean incomingNotification) {
        if (telephonyOffhook || callAudioActive || callAudioWasActive || ongoingNotification) {
            return false;
        }
        return telephonyRinging || incomingNotification;
    }

    static boolean shouldStopInactiveControlRefresh(boolean riding, boolean stopping) {
        return !riding && !stopping;
    }

    static boolean isExpired(long createdAt, long now, long timeoutMs) {
        return timeoutMs >= 0L && now >= createdAt && now - createdAt > timeoutMs;
    }

    static boolean hasElapsedDeadline(long deadlineElapsedRealtime, long nowElapsedRealtime) {
        return deadlineElapsedRealtime > 0L
                && nowElapsedRealtime >= deadlineElapsedRealtime;
    }

    static boolean isSelectionAvailable(Integer index, int itemCount) {
        return index != null && index >= 0 && index < itemCount;
    }

    static boolean shouldRestoreMediaAfterCall(boolean transitionedToIdle,
                                                boolean callAudioActive,
                                                boolean mediaWasPlaying) {
        return transitionedToIdle && !callAudioActive && mediaWasPlaying;
    }

    static boolean containsSensitiveCode(String message) {
        if (message == null) return false;
        String normalized = Normalizer.normalize(message, Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT)
                .replaceAll("[\\p{Cc}\\p{Cf}]", " ")
                .replaceAll("\\s+", " ")
                .trim();
        if (normalized.length() == 0) return false;

        boolean hasSecurityContext = SECURITY_KEYWORD_PATTERN.matcher(normalized).find()
                || SECURITY_ACTION_PATTERN.matcher(normalized).find();
        boolean standaloneContainer = STANDALONE_CODE_CONTAINER.matcher(normalized).matches();
        boolean ordinaryNumberContext = ORDINARY_NUMBER_CONTEXT.matcher(normalized).find();
        if (hasSecurityContext) {
            if (ALL_CAPS_SECURITY_CODE_PATTERN.matcher(message).find()) return true;
            if (SEPARATED_LETTER_CODE_PATTERN.matcher(normalized).find()) return true;
            if (SECURITY_VALUE_AFTER_KEYWORD_PATTERN.matcher(normalized).find()) return true;
            if (SECURITY_VALUE_BEFORE_KEYWORD_PATTERN.matcher(normalized).find()) return true;
        }

        Matcher matcher = CODE_CANDIDATE_PATTERN.matcher(normalized);
        while (matcher.find()) {
            String compact = matcher.group().replaceAll("[\\s\\-_/.:]", "");
            if (!isCodeLikeToken(compact)) continue;
            if (hasSecurityContext) return true;
            if (standaloneContainer && !ordinaryNumberContext) return true;
            if (isLikelyOtpWithoutKeyword(compact) && !ordinaryNumberContext) return true;
        }
        return false;
    }

    private static boolean isCodeLikeToken(String compact) {
        if (compact == null || compact.length() < 3 || compact.length() > 12) return false;
        int letters = 0;
        int digits = 0;
        for (int i = 0; i < compact.length(); i++) {
            int cp = compact.codePointAt(i);
            if (Character.isDigit(cp)) digits++;
            else if (Character.isLetter(cp)) letters++;
            else return false;
            if (Character.charCount(cp) == 2) i++;
        }
        if (digits >= 3 && letters == 0) return true;
        return digits >= 1 && letters >= 1 && compact.length() >= 4;
    }

    private static boolean isLikelyOtpWithoutKeyword(String compact) {
        int letters = 0;
        int digits = 0;
        for (int i = 0; i < compact.length(); i++) {
            int cp = compact.codePointAt(i);
            if (Character.isDigit(cp)) digits++;
            else if (Character.isLetter(cp)) letters++;
            if (Character.charCount(cp) == 2) i++;
        }
        if (letters == 0) return digits >= 4 && digits <= 8;
        return digits >= 2 && letters >= 2 && compact.length() <= 10;
    }

    static boolean matchesAnswerActionTitle(String rawTitle) {
        String title = normalizeActionTitle(rawTitle);
        return titleEqualsAny(title,
                "answer", "answer call", "answer video call", "accept", "accept call", "pick up", "pickup",
                "پاسخ", "پاسخ دادن", "جواب", "جواب دادن", "قبول", "قبول تماس", "بردار",
                "اجابة", "الرد", "قبول المكالمة",
                "repondre", "accepter", "decrocher",
                "responder", "aceptar", "contestar",
                "annehmen", "rispondi", "accetta", "atender", "aceitar",
                "cevapla", "kabul et", "ответить", "принять");
    }

    static boolean matchesDeclineActionTitle(String rawTitle) {
        String title = normalizeActionTitle(rawTitle);
        return titleEqualsAny(title,
                "decline", "decline call", "reject", "reject call", "dismiss",
                "رد تماس", "رد کردن", "نپذیرفتن",
                "رفض", "رفض المكالمة",
                "refuser", "rejeter", "rechazar", "ablehnen",
                "rifiuta", "recusar", "reddet", "отклонить");
    }

    static boolean matchesEndActionTitle(String rawTitle) {
        String title = normalizeActionTitle(rawTitle);
        return titleEqualsAny(title,
                "hang up", "hangup", "end", "end call", "end video call", "disconnect",
                "پایان تماس", "قطع تماس", "قطع",
                "انهاء المكالمة", "انهاء", "اغلاق المكالمة",
                "raccrocher", "terminer l appel", "colgar", "finalizar llamada",
                "auflegen", "riaggancia", "termina chiamata", "desligar",
                "aramayi kapat", "kapat", "завершить", "завершить вызов");
    }

    private static String normalizeActionTitle(String value) {
        if (value == null) return "";
        return Normalizer.normalize(value, Normalizer.Form.NFD)
                .replaceAll("\\p{InCombiningDiacriticalMarks}+", "")
                .toLowerCase(Locale.ROOT)
                .replaceAll("[^\\p{L} ]", " ")
                .replaceAll("\\s+", " ")
                .trim();
    }

    private static boolean titleEqualsAny(String title, String... candidates) {
        if (title == null || title.length() == 0) return false;
        for (String candidate : candidates) {
            if (title.equals(candidate)) return true;
        }
        return false;
    }

    static String normalizeContactName(String value) {
        if (value == null) return "";
        return Normalizer.normalize(value, Normalizer.Form.NFD)
                .replaceAll("\\p{InCombiningDiacriticalMarks}+", "")
                .toLowerCase(Locale.ROOT)
                .replaceAll("[^\\p{L}\\p{N}+ ]", " ")
                .replaceAll("\\s+", " ")
                .trim();
    }

    static int contactNameScore(String displayName, String query) {
        String normalizedName = normalizeContactName(displayName);
        String normalizedQuery = normalizeContactName(query);
        if (normalizedName.length() == 0 || normalizedQuery.length() == 0) return 0;
        if (normalizedName.equals(normalizedQuery)) return 1000;
        String[] tokens = normalizedName.split(" ");
        for (String token : tokens) {
            if (token.equals(normalizedQuery)) return 940;
        }
        if (normalizedName.startsWith(normalizedQuery + " ")) return 900;
        for (String token : tokens) {
            if (token.startsWith(normalizedQuery)) return 840;
        }
        if (normalizedName.contains(" " + normalizedQuery + " ")
                || normalizedName.endsWith(" " + normalizedQuery)) {
            return 760;
        }
        if (normalizedName.contains(normalizedQuery)) return 640;
        return 0;
    }

    static boolean isSafeSingleContactMatch(int score) {
        return score >= 840;
    }

    static long recognitionBackoffMillis(int consecutiveFailures) {
        int bounded = Math.max(1, Math.min(6, consecutiveFailures));
        return Math.min(30000L, 1000L << (bounded - 1));
    }

    static long speechWatchdogMillis(String text) {
        int length = text == null ? 0 : text.length();
        return Math.max(2500L, Math.min(25000L, length * 90L + 2500L));
    }
}
