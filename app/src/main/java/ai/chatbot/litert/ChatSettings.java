package ai.chatbot.litert;

import android.content.Context;
import android.content.SharedPreferences;

public final class ChatSettings {
    public static final String PREFS_NAME = "local_model_chat";
    private static final String KEY_LAST_MODEL_PATH = "last_model_path";
    private static final String KEY_SEARCH_ENABLED = "search_enabled";
    private static final String KEY_MAX_RESULTS = "max_results";
    private static final String KEY_RECENT_CODE = "recent_code";
    private static final String KEY_USE_GPU = "use_gpu";
    private static final String KEY_SHOW_REASONING = "show_reasoning";
    private static final String KEY_FORMAT_CODE = "format_code";
    private static final String KEY_WEATHER_LOCATION = "weather_location";

    public static final int DEFAULT_MAX_RESULTS = 10;
    public static final int MIN_MAX_RESULTS = 1;
    public static final int MAX_MAX_RESULTS = 30;
    public static final String DEFAULT_WEATHER_LOCATION = "Vienna";

    private ChatSettings() {
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public static String getLastModelPath(Context context) {
        return prefs(context).getString(KEY_LAST_MODEL_PATH, "");
    }

    public static void setLastModelPath(Context context, String path) {
        prefs(context).edit().putString(KEY_LAST_MODEL_PATH, path == null ? "" : path).apply();
    }

    public static boolean isSearchEnabled(Context context) {
        return prefs(context).getBoolean(KEY_SEARCH_ENABLED, true);
    }

    public static void setSearchEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_SEARCH_ENABLED, enabled).apply();
    }

    public static int getMaxResults(Context context) {
        return clampMaxResults(prefs(context).getInt(KEY_MAX_RESULTS, DEFAULT_MAX_RESULTS));
    }

    public static void setMaxResults(Context context, int maxResults) {
        prefs(context).edit().putInt(KEY_MAX_RESULTS, clampMaxResults(maxResults)).apply();
    }

    public static String getRecentCode(Context context) {
        String code = prefs(context).getString(KEY_RECENT_CODE, "");
        if ("d".equals(code) || "w".equals(code) || "m".equals(code) || "y".equals(code)) {
            return code;
        }
        return "";
    }

    public static void setRecentCode(Context context, String code) {
        prefs(context).edit().putString(KEY_RECENT_CODE, sanitizeRecentCode(code)).apply();
    }

    public static int getRecentIndex(Context context) {
        return recentIndexFromCode(getRecentCode(context));
    }

    public static String recentCodeFromIndex(int index) {
        if (index == 1) return "d";
        if (index == 2) return "w";
        if (index == 3) return "m";
        if (index == 4) return "y";
        return "";
    }

    public static String describeRecent(Context context) {
        String code = getRecentCode(context);
        if ("d".equals(code)) return "past day";
        if ("w".equals(code)) return "past week";
        if ("m".equals(code)) return "past month";
        if ("y".equals(code)) return "past year";
        return "any time";
    }


    public static String getDefaultWeatherLocation(Context context) {
        String value = prefs(context).getString(KEY_WEATHER_LOCATION, DEFAULT_WEATHER_LOCATION);
        value = value == null ? "" : value.trim();
        return value.isEmpty() ? DEFAULT_WEATHER_LOCATION : value;
    }

    public static void setDefaultWeatherLocation(Context context, String location) {
        String value = location == null ? "" : location.trim();
        prefs(context).edit().putString(KEY_WEATHER_LOCATION, value.isEmpty() ? DEFAULT_WEATHER_LOCATION : value).apply();
    }

    public static boolean isGpuEnabled(Context context) {
        return prefs(context).getBoolean(KEY_USE_GPU, false);
    }

    public static void setGpuEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_USE_GPU, enabled).apply();
    }

    public static boolean isShowReasoningEnabled(Context context) {
        return prefs(context).getBoolean(KEY_SHOW_REASONING, true);
    }

    public static void setShowReasoningEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_SHOW_REASONING, enabled).apply();
    }

    public static boolean isCodeFormattingEnabled(Context context) {
        return prefs(context).getBoolean(KEY_FORMAT_CODE, true);
    }

    public static void setCodeFormattingEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_FORMAT_CODE, enabled).apply();
    }

    public static int clampMaxResults(int value) {
        return Math.max(MIN_MAX_RESULTS, Math.min(MAX_MAX_RESULTS, value));
    }

    private static int recentIndexFromCode(String code) {
        if ("d".equals(code)) return 1;
        if ("w".equals(code)) return 2;
        if ("m".equals(code)) return 3;
        if ("y".equals(code)) return 4;
        return 0;
    }

    private static String sanitizeRecentCode(String code) {
        if ("d".equals(code) || "w".equals(code) || "m".equals(code) || "y".equals(code)) {
            return code;
        }
        return "";
    }
}
