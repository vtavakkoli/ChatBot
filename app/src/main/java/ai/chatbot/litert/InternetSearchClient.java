package ai.chatbot.litert;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.TimeZone;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Better InternetSearchClient for small local Android LLMs.
 *
 * Improvements over the previous version:
 * - The search result snippet is not trusted as final evidence.
 * - Pages are opened, cleaned, chunked, and ranked globally by query relevance.
 * - Image evidence is extracted from og:image/twitter:image/img alt/title/nearby text.
 * - The prompt explicitly tells the model when image evidence is only metadata.
 *
 * Important: call search(...) from a background thread, not the Android UI thread.
 */
public class InternetSearchClient {
    private static final int MAX_CANDIDATES = 26;
    private static final int MAX_OPENED_LINKS = 10;
    private static final int MAX_TOP_CHUNKS = 10;
    private static final int MAX_TOP_IMAGES = 6;
    private static final int MAX_PROMPT_CONTEXT_CHARS = 5200;
    private static final int MAX_SOURCE_CHARS = 520;
    private static final int MAX_DOWNLOAD_CHARS = 650000;

    public static class SearchResult {
        public final String contextForPrompt;
        public final String displayText;
        public final boolean hasUsefulResults;
        public final List<ImageSource> imageSources;

        /**
         * If non-empty, this is a deterministic answer produced from structured data
         * such as Yahoo/Stooq quote JSON/CSV. For live price questions, prefer showing
         * this directly instead of asking a tiny local LLM to infer the answer.
         */
        public final String directAnswer;

        public SearchResult(String contextForPrompt, String displayText, boolean hasUsefulResults) {
            this(contextForPrompt, displayText, hasUsefulResults, new ArrayList<ImageSource>(), "");
        }

        public SearchResult(String contextForPrompt, String displayText, boolean hasUsefulResults, List<ImageSource> imageSources) {
            this(contextForPrompt, displayText, hasUsefulResults, imageSources, "");
        }

        public SearchResult(String contextForPrompt, String displayText, boolean hasUsefulResults, List<ImageSource> imageSources, String directAnswer) {
            this.contextForPrompt = contextForPrompt;
            this.displayText = displayText;
            this.hasUsefulResults = hasUsefulResults;
            this.imageSources = imageSources == null ? new ArrayList<ImageSource>() : imageSources;
            this.directAnswer = directAnswer == null ? "" : directAnswer;
        }
    }

    public static class ImageSource {
        public final String imageUrl;
        public final String pageUrl;
        public final String pageTitle;
        public final String altText;
        public final String captionOrNearbyText;
        public final double score;

        ImageSource(String imageUrl, String pageUrl, String pageTitle, String altText, String captionOrNearbyText, double score) {
            this.imageUrl = clean(imageUrl);
            this.pageUrl = clean(pageUrl);
            this.pageTitle = clean(pageTitle);
            this.altText = clean(altText);
            this.captionOrNearbyText = clean(captionOrNearbyText);
            this.score = score;
        }
    }

    public interface StatusCallback {
        void onStatus(String status);
    }

    public static class SearchOptions {
        public final int maxResults;
        /**
         * Same meaning as DDGS timelimit: d=day, w=week, m=month, y=year, empty=no limit.
         */
        public final String timelimit;
        /**
         * Used only when a weather/advice question has no explicit city, for example
         * "Should I take an umbrella tomorrow?".
         */
        public final String defaultWeatherLocation;

        /**
         * Optional JSON/text plan produced by the local model before tool execution.
         * The deterministic planner validates this hint and never trusts it blindly.
         */
        public final String agentPlanHint;

        public SearchOptions() {
            this(10, "", "Vienna", "");
        }

        public SearchOptions(int maxResults, String timelimit) {
            this(maxResults, timelimit, "Vienna", "");
        }

        public SearchOptions(int maxResults, String timelimit, String defaultWeatherLocation) {
            this(maxResults, timelimit, defaultWeatherLocation, "");
        }

        public SearchOptions(int maxResults, String timelimit, String defaultWeatherLocation, String agentPlanHint) {
            this.maxResults = clamp(maxResults, 1, 30);
            this.timelimit = normalizeTimelimit(timelimit);
            String weatherLocation = clean(defaultWeatherLocation);
            this.defaultWeatherLocation = weatherLocation.isEmpty() ? "Vienna" : weatherLocation;
            this.agentPlanHint = clean(agentPlanHint);
        }

        public boolean hasTimeLimit() {
            return !timelimit.isEmpty();
        }

        public String describeTimeLimit() {
            if (timelimit.equals("d")) return "past day";
            if (timelimit.equals("w")) return "past week";
            if (timelimit.equals("m")) return "past month";
            if (timelimit.equals("y")) return "past year";
            return "no time limit";
        }
    }

    private static class ToolPlan {
        final boolean weather;
        final boolean market;
        final boolean currency;
        final boolean calculator;
        final String status;
        final String debugLine;

        ToolPlan(boolean weather, boolean market, boolean currency, boolean calculator, String status, String debugLine) {
            this.weather = weather;
            this.market = market;
            this.currency = currency;
            this.calculator = calculator;
            this.status = clean(status);
            this.debugLine = clean(debugLine);
        }
    }

    private static class SearchItem {
        final String title;
        final String snippet;
        final String url;
        final String source;
        String finalUrl = "";
        String fetchStatus = "not opened";
        final List<TextChunk> chunks = new ArrayList<>();
        final List<ImageSource> images = new ArrayList<>();

        SearchItem(String title, String snippet, String url, String source) {
            this.title = clean(title);
            this.snippet = clean(snippet);
            this.url = clean(url);
            this.source = source == null ? "Web" : clean(source);
        }
    }

    private static class TextChunk {
        final SearchItem item;
        final String text;
        final double score;

        TextChunk(SearchItem item, String text, double score) {
            this.item = item;
            this.text = clean(text);
            this.score = score;
        }
    }

    private static class MarketQuote {
        final String label;
        final String price;
        final String currency;
        final String timestamp;
        final String provider;
        final String url;
        final String extra;
        final String answerOverride;

        MarketQuote(String label, String price, String currency, String timestamp, String provider, String url, String extra) {
            this(label, price, currency, timestamp, provider, url, extra, "");
        }

        MarketQuote(String label, String price, String currency, String timestamp, String provider, String url, String extra, String answerOverride) {
            this.label = clean(label);
            this.price = clean(price);
            this.currency = clean(currency);
            this.timestamp = clean(timestamp);
            this.provider = clean(provider);
            this.url = clean(url);
            this.extra = clean(extra);
            this.answerOverride = clean(answerOverride);
        }

        String evidence() {
            StringBuilder e = new StringBuilder();
            e.append("Structured live market quote: ").append(label);
            if (!price.isEmpty()) e.append(" = ").append(price);
            if (!currency.isEmpty()) e.append(" ").append(currency);
            if (!timestamp.isEmpty()) e.append(", timestamp ").append(timestamp);
            if (!provider.isEmpty()) e.append(", provider ").append(provider);
            if (!extra.isEmpty()) e.append(". ").append(extra);
            e.append(". Market data can be delayed.");
            return clean(e.toString());
        }

        String answer() {
            if (!answerOverride.isEmpty()) return answerOverride;
            StringBuilder a = new StringBuilder();
            a.append(label).append(": ").append(price);
            if (!currency.isEmpty()) a.append(" ").append(currency);
            if (!timestamp.isEmpty()) a.append(" (latest available timestamp: ").append(timestamp).append(")");
            if (!provider.isEmpty()) a.append(". Source: ").append(provider).append(".");
            a.append(" Market data may be delayed.");
            return clean(a.toString());
        }
    }

    private static class WeatherDay {
        final String date;
        final int code;
        final String condition;
        final String high;
        final String low;
        final int precipitationProbability;
        final String precipitationUnit;

        WeatherDay(String date, int code, String condition, String high, String low, int precipitationProbability, String precipitationUnit) {
            this.date = clean(date);
            this.code = code;
            this.condition = clean(condition);
            this.high = clean(high);
            this.low = clean(low);
            this.precipitationProbability = precipitationProbability;
            this.precipitationUnit = clean(precipitationUnit).isEmpty() ? "%" : clean(precipitationUnit);
        }

        String line() {
            StringBuilder line = new StringBuilder();
            if (!date.isEmpty()) line.append(date).append(": ");
            if (!condition.isEmpty()) line.append(condition);
            if (!high.isEmpty() || !low.isEmpty()) {
                if (line.length() > 0 && line.charAt(line.length() - 1) != ' ') line.append(", ");
                line.append("high ").append(high).append(", low ").append(low);
            }
            if (precipitationProbability >= 0) {
                if (line.length() > 0 && line.charAt(line.length() - 1) != ' ') line.append(", ");
                line.append(precipitationProbability).append(" ").append(precipitationUnit).append(" precipitation");
            }
            return clean(line.toString());
        }
    }

    private static class WeatherReport {
        final String location;
        final String currentTime;
        final String temperature;
        final String humidity;
        final String condition;
        final String wind;
        final List<String> forecastLines;
        final List<WeatherDay> forecastDays;
        final String provider;
        final String url;
        final String answerOverride;

        WeatherReport(String location, String currentTime, String temperature, String humidity, String condition, String wind, List<String> forecastLines, List<WeatherDay> forecastDays, String provider, String url, String answerOverride) {
            this.location = clean(location);
            this.currentTime = clean(currentTime);
            this.temperature = clean(temperature);
            this.humidity = clean(humidity);
            this.condition = clean(condition);
            this.wind = clean(wind);
            this.forecastLines = forecastLines == null ? new ArrayList<String>() : forecastLines;
            this.forecastDays = forecastDays == null ? new ArrayList<WeatherDay>() : forecastDays;
            this.provider = clean(provider);
            this.url = clean(url);
            this.answerOverride = clean(answerOverride);
        }

        WeatherReport withAnswerOverride(String answer) {
            return new WeatherReport(location, currentTime, temperature, humidity, condition, wind, forecastLines, forecastDays, provider, url, answer);
        }

        String evidence() {
            StringBuilder e = new StringBuilder();
            e.append("Structured weather forecast for ").append(location);
            if (!currentTime.isEmpty()) e.append(" at ").append(currentTime);
            if (!temperature.isEmpty()) e.append(": temperature ").append(temperature);
            if (!condition.isEmpty()) e.append(", condition ").append(condition);
            if (!humidity.isEmpty()) e.append(", humidity ").append(humidity);
            if (!wind.isEmpty()) e.append(", wind ").append(wind);
            if (!forecastLines.isEmpty()) e.append(". Forecast: ").append(join(forecastLines, " | "));
            if (!provider.isEmpty()) e.append(". Provider: ").append(provider);
            return clean(e.toString());
        }

        String answer() {
            if (!answerOverride.isEmpty()) return answerOverride;
            StringBuilder a = new StringBuilder();
            a.append("Weather in ").append(location);
            if (!currentTime.isEmpty()) a.append(" (latest available: ").append(currentTime).append(")");
            a.append(":");
            if (!temperature.isEmpty()) a.append(" ").append(temperature);
            if (!condition.isEmpty()) a.append(", ").append(condition);
            if (!humidity.isEmpty()) a.append(", humidity ").append(humidity);
            if (!wind.isEmpty()) a.append(", wind ").append(wind);
            if (!forecastLines.isEmpty()) {
                a.append(". Forecast: ").append(join(forecastLines, "; "));
            }
            if (!provider.isEmpty()) a.append(". Source: ").append(provider).append(".");
            return clean(a.toString());
        }
    }

    private static class CurrencyMention {
        final String code;
        final String name;
        final int start;
        final int end;

        CurrencyMention(String code, String name, int start, int end) {
            this.code = clean(code).toUpperCase(Locale.US);
            this.name = clean(name);
            this.start = start;
            this.end = end;
        }
    }

    private static class CurrencyRequest {
        final double amount;
        final String amountText;
        final String fromCurrency;
        final String toCurrency;
        final String fromName;
        final String toName;

        CurrencyRequest(double amount, String amountText, String fromCurrency, String toCurrency, String fromName, String toName) {
            this.amount = amount;
            this.amountText = clean(amountText);
            this.fromCurrency = clean(fromCurrency).toUpperCase(Locale.US);
            this.toCurrency = clean(toCurrency).toUpperCase(Locale.US);
            this.fromName = clean(fromName);
            this.toName = clean(toName);
        }
    }

    private static class CurrencyConversion {
        final CurrencyRequest request;
        final double rate;
        final String date;
        final String provider;
        final String url;

        CurrencyConversion(CurrencyRequest request, double rate, String date, String provider, String url) {
            this.request = request;
            this.rate = rate;
            this.date = clean(date);
            this.provider = clean(provider);
            this.url = clean(url);
        }

        double convertedAmount() {
            return request == null ? Double.NaN : request.amount * rate;
        }

        String evidence() {
            if (request == null) return "Structured currency conversion unavailable.";
            StringBuilder e = new StringBuilder();
            e.append("Structured currency conversion: ")
                    .append(formatAmount(request.amount)).append(" ").append(request.fromCurrency)
                    .append(" × ").append(formatFxRate(rate))
                    .append(" = ").append(formatAmount(convertedAmount())).append(" ").append(request.toCurrency);
            if (!date.isEmpty()) e.append(", rate date ").append(date);
            if (!provider.isEmpty()) e.append(", provider ").append(provider);
            e.append(". Exchange rates may be delayed/reference rates.");
            return clean(e.toString());
        }

        String answer() {
            if (request == null) return "Currency conversion unavailable.";
            StringBuilder a = new StringBuilder();
            a.append(formatAmount(request.amount)).append(" ").append(request.fromCurrency)
                    .append(" is about ")
                    .append(formatAmount(convertedAmount())).append(" ").append(request.toCurrency);
            if (!request.toName.isEmpty() && !request.toName.equalsIgnoreCase(request.toCurrency)) {
                a.append(" (").append(request.toName).append(")");
            }
            a.append(".");
            a.append(" Rate: 1 ").append(request.fromCurrency).append(" = ").append(formatFxRate(rate)).append(" ").append(request.toCurrency);
            if (!date.isEmpty()) a.append(" on ").append(date);
            if (!provider.isEmpty()) a.append(". Source: ").append(provider);
            a.append(". Exchange rates may be delayed/reference rates.");
            return clean(a.toString());
        }
    }

    private static class CalculationResult {
        final String expression;
        final double value;

        CalculationResult(String expression, double value) {
            this.expression = clean(expression);
            this.value = value;
        }

        String evidence() {
            return "Structured calculator result: " + expression + " = " + formatAmount(value) + ".";
        }

        String answer() {
            return expression + " = " + formatAmount(value);
        }
    }

    private static class DownloadResult {
        final String text;
        final String finalUrl;
        final String contentType;

        DownloadResult(String text, String finalUrl, String contentType) {
            this.text = text == null ? "" : text;
            this.finalUrl = finalUrl == null ? "" : finalUrl;
            this.contentType = contentType == null ? "" : contentType;
        }
    }

    public SearchResult search(String query) throws Exception {
        return search(query, new SearchOptions(), null);
    }

    public SearchResult search(String query, SearchOptions options, StatusCallback callback) throws Exception {
        SearchOptions opts = options == null ? new SearchOptions() : options;
        String q = clean(query);
        List<String> debug = new ArrayList<>();
        List<SearchItem> items = new ArrayList<>();

        if (q.isEmpty()) {
            return new SearchResult("No query was provided.", "No query was provided.", false);
        }

        int candidateLimit = Math.min(40, Math.max(8, opts.maxResults * 3));
        int maxOpenedLinks = Math.min(12, Math.max(1, opts.maxResults));
        int maxTopChunks = Math.max(1, opts.maxResults);
        int maxTopImages = Math.min(MAX_TOP_IMAGES, Math.max(1, opts.maxResults));

        notifyStatus(callback, "Search: preparing query \"" + shorten(q, 70) + "\" (max results " + opts.maxResults + ", " + opts.describeTimeLimit() + ")");
        if (opts.hasTimeLimit()) debug.add("time filter requested: " + opts.describeTimeLimit());

        ToolPlan plan = planTools(q, opts);
        debug.add("tool plan: " + plan.debugLine);
        notifyStatus(callback, "Search planner: " + plan.status);

        notifyStatus(callback, "Search: checking structured sources");
        WeatherReport directWeather = plan.weather ? tryAddWeatherForecast(q, opts, items, debug, callback) : null;
        CurrencyConversion directCurrency = directWeather == null && plan.currency ? tryAddCurrencyConversion(q, items, debug, callback) : null;
        CalculationResult directCalculation = directWeather == null && directCurrency == null && plan.calculator ? tryAddCalculation(q, items, debug, callback) : null;
        MarketQuote directQuote = directWeather == null && directCurrency == null && directCalculation == null && plan.market ? tryAddMarketQuote(q, items, debug, callback) : null;

        if (directWeather != null) {
            debug.add("structured weather data available; generic web search skipped to avoid stale weather snippets");
            List<SearchItem> uniqueWeather = rankSearchItems(dedupe(items, candidateLimit), q);
            List<TextChunk> weatherChunks = rankChunks(uniqueWeather, maxTopChunks);
            if (weatherChunks.isEmpty()) addSnippetFallbackChunks(q, uniqueWeather, weatherChunks, maxTopChunks);
            String directAnswer = directWeather.answer();
            notifyStatus(callback, "Search: ready with structured Open-Meteo weather for " + directWeather.location);
            return new SearchResult(
                    buildPromptContext(q, weatherChunks, new ArrayList<ImageSource>(), debug, directAnswer),
                    buildDisplayText(weatherChunks, new ArrayList<ImageSource>(), debug, directAnswer, opts),
                    true,
                    new ArrayList<ImageSource>(),
                    directAnswer
            );
        }

        if (directCurrency != null) {
            debug.add("structured currency conversion available; generic web search skipped to avoid stale FX snippets");
            List<SearchItem> uniqueCurrency = rankSearchItems(dedupe(items, candidateLimit), q);
            List<TextChunk> currencyChunks = rankChunks(uniqueCurrency, maxTopChunks);
            if (currencyChunks.isEmpty()) addSnippetFallbackChunks(q, uniqueCurrency, currencyChunks, maxTopChunks);
            String directAnswer = directCurrency.answer();
            notifyStatus(callback, "Search: ready with structured Frankfurter currency conversion");
            return new SearchResult(
                    buildPromptContext(q, currencyChunks, new ArrayList<ImageSource>(), debug, directAnswer),
                    buildDisplayText(currencyChunks, new ArrayList<ImageSource>(), debug, directAnswer, opts),
                    true,
                    new ArrayList<ImageSource>(),
                    directAnswer
            );
        }

        if (directCalculation != null) {
            debug.add("structured calculation available; web search skipped");
            List<SearchItem> uniqueCalculation = rankSearchItems(dedupe(items, candidateLimit), q);
            List<TextChunk> calculationChunks = rankChunks(uniqueCalculation, maxTopChunks);
            if (calculationChunks.isEmpty()) addSnippetFallbackChunks(q, uniqueCalculation, calculationChunks, maxTopChunks);
            String directAnswer = directCalculation.answer();
            notifyStatus(callback, "Search: ready with local calculator result");
            return new SearchResult(
                    buildPromptContext(q, calculationChunks, new ArrayList<ImageSource>(), debug, directAnswer),
                    buildDisplayText(calculationChunks, new ArrayList<ImageSource>(), debug, directAnswer, opts),
                    true,
                    new ArrayList<ImageSource>(),
                    directAnswer
            );
        }

        if (directQuote != null && (!directQuote.answerOverride.isEmpty() || shouldReturnStructuredMarketOnly(q))) {
            debug.add("structured market data available; generic web search skipped to avoid stale market snippets");
            List<SearchItem> uniqueMarket = rankSearchItems(dedupe(items, candidateLimit), q);
            List<TextChunk> marketChunks = rankChunks(uniqueMarket, maxTopChunks);
            if (marketChunks.isEmpty()) addSnippetFallbackChunks(q, uniqueMarket, marketChunks, maxTopChunks);
            String directAnswer = directQuote.answer();
            notifyStatus(callback, "Search: ready with structured market/FX data");
            return new SearchResult(
                    buildPromptContext(q, marketChunks, new ArrayList<ImageSource>(), debug, directAnswer),
                    buildDisplayText(marketChunks, new ArrayList<ImageSource>(), debug, directAnswer, opts),
                    true,
                    new ArrayList<ImageSource>(),
                    directAnswer
            );
        }

        notifyStatus(callback, "Search: querying DuckDuckGo HTML text search");
        tryAddDuckDuckGoHtml(q, items, debug, opts, candidateLimit);

        if (countLinks(items) < Math.min(5, opts.maxResults)) {
            notifyStatus(callback, "Search: DuckDuckGo HTML returned few results; trying Lite fallback");
            tryAddDuckDuckGoLite(q, items, debug, opts, candidateLimit);
        }

        notifyStatus(callback, "Search: checking DuckDuckGo instant answers");
        tryAddDuckDuckGoInstant(q, items, debug, candidateLimit);

        if (opts.hasTimeLimit() || looksCurrentQuestion(q) || countLinks(items) < 5) {
            notifyStatus(callback, "Search: checking Google News RSS");
            tryAddGoogleNews(q, items, debug, opts, Math.max(3, Math.min(candidateLimit, opts.maxResults + 4)));
        }

        List<SearchItem> unique = rankSearchItems(dedupe(items, candidateLimit), q);
        notifyStatus(callback, "Search: found " + unique.size() + " ranked candidate sources; opening up to " + maxOpenedLinks + " pages");
        fetchPagesAndBuildEvidence(q, unique, debug, maxOpenedLinks, callback);

        notifyStatus(callback, "Search: ranking evidence and preparing citations");
        List<TextChunk> topChunks = rankChunks(unique, maxTopChunks);
        List<ImageSource> topImages = rankImages(unique, maxTopImages);

        if (topChunks.isEmpty()) addSnippetFallbackChunks(q, unique, topChunks, maxTopChunks);
        boolean ok = !topChunks.isEmpty() || !topImages.isEmpty();
        if (!ok) {
            String notes = debug.isEmpty() ? "No useful public web evidence was retrieved." : join(debug, "; ");
            notifyStatus(callback, "Search: finished without useful evidence");
            return new SearchResult("WEB RAG FAILED. " + notes, "Web/image RAG failed. " + notes, false);
        }

        String directAnswer = directQuote == null ? "" : directQuote.answer();
        notifyStatus(callback, "Search: ready with " + topChunks.size() + " text source(s) and " + topImages.size() + " image source(s)");
        return new SearchResult(
                buildPromptContext(q, topChunks, topImages, debug, directAnswer),
                buildDisplayText(topChunks, topImages, debug, directAnswer, opts),
                true,
                topImages,
                directAnswer
        );
    }

    private void tryAddDuckDuckGoHtml(String query, List<SearchItem> items, List<String> debug, SearchOptions options, int maxItems) {
        try {
            // DDGS uses DuckDuckGo's HTML endpoint with a POST payload. It is more stable
            // than scraping the modern JavaScript page and usually gives cleaner text results.
            String payload = "q=" + URLEncoder.encode(query, StandardCharsets.UTF_8.name()) +
                    "&b=&l=" + URLEncoder.encode("wt-wt", StandardCharsets.UTF_8.name()) +
                    "&kl=" + URLEncoder.encode("wt-wt", StandardCharsets.UTF_8.name());
            if (options != null && options.hasTimeLimit()) {
                payload += "&df=" + URLEncoder.encode(options.timelimit, StandardCharsets.UTF_8.name());
            }
            String html = downloadPostText(
                    "https://html.duckduckgo.com/html/",
                    payload,
                    "text/html,application/xhtml+xml,*/*",
                    520000
            ).text;
            int found = parseDuckDuckGoTextResults(html, "DuckDuckGo HTML", items, maxItems);
            if (found == 0) {
                debug.add("DuckDuckGo HTML returned no parseable results");
            }
        } catch (Exception e) {
            debug.add("DuckDuckGo HTML failed: " + e.getClass().getSimpleName());
        }
    }

    private void tryAddDuckDuckGoLite(String query, List<SearchItem> items, List<String> debug, SearchOptions options, int maxItems) {
        try {
            String url = "https://lite.duckduckgo.com/lite/?q=" + URLEncoder.encode(query, StandardCharsets.UTF_8.name()) + duckDuckGoTimeParam(options);
            String html = downloadText(url, "text/html,*/*", 420000).text;
            int found = parseDuckDuckGoTextResults(html, "DuckDuckGo Lite", items, maxItems);
            if (found == 0) {
                debug.add("DuckDuckGo Lite returned no parseable results");
            }
        } catch (Exception e) {
            debug.add("DuckDuckGo Lite failed: " + e.getClass().getSimpleName());
        }
    }

    private int parseDuckDuckGoTextResults(String html, String source, List<SearchItem> items, int maxItems) {
        if (html == null || html.isEmpty()) return 0;
        int before = items.size();
        Set<String> seen = new LinkedHashSet<>();
        for (SearchItem existing : items) {
            if (!existing.url.isEmpty()) seen.add(normalizeKeyUrl(existing.url));
        }

        // DDGS extracts each result from a div whose class contains "body",
        // then reads h2 text, the first link href, and anchor/snippet text.
        Pattern bodyBlock = Pattern.compile("(?is)<div[^>]+class=[\"'][^\"']*body[^\"']*[\"'][^>]*>(.*?)</div>");
        Matcher bm = bodyBlock.matcher(html);
        while (bm.find() && items.size() - before < maxItems) {
            addDuckDuckGoBodyBlock(bm.group(1), source, items, seen);
        }

        Pattern primary = Pattern.compile("(?is)<a[^>]+class=[\"'][^\"']*(?:result__a|result-link)[^\"']*[\"'][^>]+href=[\"']([^\"']+)[\"'][^>]*>(.*?)</a>");
        Matcher m = primary.matcher(html);
        while (m.find() && items.size() - before < maxItems) {
            addDuckDuckGoMatch(html, m.end(), m.group(1), m.group(2), source, items, seen);
        }

        if (items.size() == before) {
            Pattern fallback = Pattern.compile("(?is)<a[^>]+href=[\"']([^\"']*(?:uddg=|duckduckgo\\.com/l/|https?://)[^\"']+)[\"'][^>]*>(.*?)</a>");
            Matcher fm = fallback.matcher(html);
            while (fm.find() && items.size() - before < maxItems) {
                addDuckDuckGoMatch(html, fm.end(), fm.group(1), fm.group(2), source, items, seen);
            }
        }

        return items.size() - before;
    }

    private void addDuckDuckGoBodyBlock(String block, String source, List<SearchItem> items, Set<String> seen) {
        if (block == null || block.isEmpty()) return;
        String href = normalizeDuckDuckGoUrl(firstNonEmpty(
                extractFirst(block, "(?is)<a[^>]+href=[\"']([^\"']+)[\"']"),
                extractFirst(block, "(?is)<a[^>]+class=[\"'][^\"']*result__a[^\"']*[\"'][^>]+href=[\"']([^\"']+)[\"']")
        ));
        String title = stripHtml(firstNonEmpty(
                extractFirst(block, "(?is)<h2[^>]*>(.*?)</h2>"),
                extractFirst(block, "(?is)<a[^>]+class=[\"'][^\"']*(?:result__a|result-link)[^\"']*[\"'][^>]*>(.*?)</a>")
        ));
        String snippet = stripHtml(firstNonEmpty(
                extractFirst(block, "(?is)<a[^>]*class=[\"'][^\"']*result__snippet[^\"']*[\"'][^>]*>(.*?)</a>"),
                extractFirst(block, "(?is)<div[^>]*class=[\"'][^\"']*result__snippet[^\"']*[\"'][^>]*>(.*?)</div>"),
                block
        ));
        if (snippet.equals(title)) snippet = "";
        addSearchItemIfNew(title, removeUrls(snippet), href, source, items, seen);
    }

    private void addSearchItemIfNew(String title, String snippet, String href, String source, List<SearchItem> items, Set<String> seen) {
        if (!isFetchableUrl(href) || title.isEmpty() || looksLikeNavigation(title)) return;
        String key = normalizeKeyUrl(href);
        if (!seen.add(key)) return;
        items.add(new SearchItem(title, snippet, href, source));
    }

    private void addDuckDuckGoMatch(String html, int anchorEnd, String rawHref, String rawTitle, String source, List<SearchItem> items, Set<String> seen) {
        String href = normalizeDuckDuckGoUrl(rawHref);
        String title = stripHtml(rawTitle);
        if (!isFetchableUrl(href) || title.isEmpty() || looksLikeNavigation(title)) return;
        String tail = html.substring(anchorEnd, Math.min(html.length(), anchorEnd + 2600));
        String snippet = stripHtml(firstNonEmpty(
                extractFirst(tail, "(?is)<a[^>]*class=[\"'][^\"']*result__snippet[^\"']*[\"'][^>]*>(.*?)</a>"),
                extractFirst(tail, "(?is)<div[^>]*class=[\"'][^\"']*result__snippet[^\"']*[\"'][^>]*>(.*?)</div>"),
                extractFirst(tail, "(?is)<td[^>]*class=[\"'][^\"']*result-snippet[^\"']*[\"'][^>]*>(.*?)</td>"),
                extractFirst(tail, "(?is)<span[^>]*class=[\"'][^\"']*result__snippet[^\"']*[\"'][^>]*>(.*?)</span>")
        ));
        addSearchItemIfNew(title, removeUrls(snippet), href, source, items, seen);
    }

    private void tryAddDuckDuckGoInstant(String query, List<SearchItem> items, List<String> debug, int maxItems) {
        try {
            String url = "https://api.duckduckgo.com/?q=" + URLEncoder.encode(query, StandardCharsets.UTF_8.name()) + "&format=json&no_html=1&skip_disambig=0";
            JSONObject json = new JSONObject(downloadText(url, "application/json,*/*", 300000).text);
            String abs = json.optString("AbstractText", "");
            String heading = json.optString("Heading", "");
            String absUrl = json.optString("AbstractURL", "");
            if (!abs.trim().isEmpty()) {
                SearchItem item = new SearchItem(heading.isEmpty() ? "DuckDuckGo instant answer" : heading, abs, absUrl, "DuckDuckGo Instant Answer");
                item.fetchStatus = "instant answer";
                item.chunks.add(new TextChunk(item, abs, 900));
                items.add(item);
            }
            flattenRelatedTopics(json.optJSONArray("RelatedTopics"), items, 0, maxItems);
        } catch (Exception e) {
            debug.add("DuckDuckGo API failed: " + e.getClass().getSimpleName());
        }
    }

    private void flattenRelatedTopics(JSONArray arr, List<SearchItem> out, int depth, int maxItems) {
        if (arr == null || depth > 2 || out.size() >= maxItems) return;
        for (int i = 0; i < arr.length() && out.size() < maxItems; i++) {
            JSONObject obj = arr.optJSONObject(i);
            if (obj == null) continue;
            String text = obj.optString("Text", "");
            String url = obj.optString("FirstURL", "");
            if (!text.trim().isEmpty()) out.add(new SearchItem(titleFromText(text), text, url, "DuckDuckGo RelatedTopic"));
            flattenRelatedTopics(obj.optJSONArray("Topics"), out, depth + 1, maxItems);
        }
    }

    private void tryAddGoogleNews(String query, List<SearchItem> items, List<String> debug, SearchOptions options, int maxItems) {
        try {
            String newsQuery = googleNewsQuery(query, options);
            String url = "https://news.google.com/rss/search?q=" + URLEncoder.encode(newsQuery, StandardCharsets.UTF_8.name()) + "&hl=en-US&gl=US&ceid=US:en";
            String xml = downloadText(url, "application/rss+xml,application/xml,text/xml,*/*", 260000).text;
            Matcher m = Pattern.compile("(?is)<item>(.*?)</item>").matcher(xml);
            int found = 0;
            while (m.find() && found < maxItems) {
                String block = m.group(1);
                String title = xmlTag(block, "title");
                String link = xmlTag(block, "link");
                String desc = removeUrls(stripHtml(xmlTag(block, "description")));
                String date = xmlTag(block, "pubDate");
                if (!title.isEmpty()) {
                    String cleanTitle = stripHtml(title);
                    // For live price queries, old prediction articles are harmful evidence.
                    if (looksCurrentQuestion(query) && looksStaleNewsTitle(cleanTitle)) continue;
                    items.add(new SearchItem(cleanTitle, clean(desc + " " + date), shorten(link, 180), "Google News RSS"));
                    found++;
                }
            }
        } catch (Exception e) {
            debug.add("Google News failed: " + e.getClass().getSimpleName());
        }
    }

    private ToolPlan planTools(String query, SearchOptions options) {
        String lower = clean(query).toLowerCase(Locale.US);
        String llmPlan = clean(options == null ? "" : options.agentPlanHint);
        String llmTool = toolNameFromAgentPlan(llmPlan);
        String llmNote = llmTool.isEmpty() ? "" : "local LLM planner suggested " + llmTool + "; ";

        // Deterministic guards have priority. The local planner is useful, but tiny local
        // models sometimes miss typos or ambiguous phrasing, so each tool validates inputs.
        if (looksWeatherQuestion(query) || llmTool.equals("weather")) {
            String city = extractWeatherCity(query, options);
            String locationNote = city.isEmpty() ? "configured default weather location" : city;
            String reason = wantsUmbrellaAdvice(query)
                    ? "umbrella/rain advice requires forecast data"
                    : "weather question requires current weather/forecast data";
            return new ToolPlan(
                    true,
                    false,
                    false,
                    false,
                    "weather forecast tool selected",
                    llmNote + "weather → Open-Meteo geocoding → Open-Meteo forecast → deterministic answer; location: " + locationNote + "; reason: " + reason
            );
        }

        // Market/quote questions must be checked before generic currency conversion.
        // Example: "gold price in euro per gram" contains a currency word (euro),
        // but the correct tool is metals/market quote + FX/unit conversion, not
        // a plain EUR→? currency converter.
        if (looksMarketDataQuestion(lower) || looksPreciousMetalPriceQuestion(query) || llmTool.equals("market")
                || (llmTool.equals("currency") && looksPreciousMetalPriceQuestion(query))) {
            String marketReason = looksMarketComparisonQuestion(query)
                    ? "multi-asset comparison requires multiple structured market quotes and deterministic math"
                    : looksPreciousMetalPriceQuestion(query)
                    ? "precious metal price requires market quote + FX/unit conversion"
                    : looksOilPriceQuestion(query)
                    ? "oil/commodity price requires structured market quote data"
                    : "market quote requires structured quote data";
            return new ToolPlan(
                    false,
                    true,
                    false,
                    false,
                    "market/quote tool selected",
                    llmNote + "market/FX/metals → structured quote APIs → Frankfurter FX if needed → unit conversion if needed → deterministic answer; reason: " + marketReason
            );
        }

        if (looksCurrencyConversionQuestion(query) || llmTool.equals("currency")) {
            CurrencyRequest req = extractCurrencyRequest(query);
            String requestLine = req == null
                    ? "currency conversion requested; amount/source/target will be validated"
                    : formatAmount(req.amount) + " " + req.fromCurrency + " → " + req.toCurrency;
            return new ToolPlan(
                    false,
                    false,
                    true,
                    false,
                    "currency conversion tool selected",
                    llmNote + "currency → parse amount/currencies → Frankfurter FX API → deterministic calculation; request: " + requestLine
            );
        }

        if (looksCalculatorQuestion(query) || llmTool.equals("calculator")) {
            return new ToolPlan(
                    false,
                    false,
                    false,
                    true,
                    "calculator tool selected",
                    llmNote + "calculator → parse safe arithmetic expression → deterministic result"
            );
        }

        return new ToolPlan(
                false,
                false,
                false,
                false,
                "web search selected",
                llmNote + "general web → DuckDuckGo HTML → Lite fallback → instant answers/news if useful → open pages → chunk/rank → local model answer"
        );
    }

    private static String toolNameFromAgentPlan(String rawPlan) {
        String p = clean(rawPlan).toLowerCase(Locale.US);
        if (p.isEmpty()) return "";
        if (containsAny(p, "currency", "currency_converter", "fx", "exchange_rate", "convert_currency")) return "currency";
        if (containsAny(p, "weather", "forecast", "umbrella", "rain")) return "weather";
        if (containsAny(p, "calculator", "math", "arithmetic")) return "calculator";
        if (containsAny(p, "market", "quote", "stock", "metal", "commodity", "commodities", "gold", "silver", "oil", "crude", "brent", "wti", "crypto")) return "market";
        if (containsAny(p, "web", "search")) return "web";
        return "";
    }

    private WeatherReport tryAddWeatherForecast(String query, SearchOptions options, List<SearchItem> items, List<String> debug, StatusCallback callback) {
        if (!looksWeatherQuestion(query)) return null;
        String extractedCity = extractWeatherCity(query, options);
        String city = extractedCity;
        boolean usedDefaultLocation = false;
        if (city.isEmpty()) {
            city = clean(options == null ? "" : options.defaultWeatherLocation);
            usedDefaultLocation = true;
        }
        if (city.isEmpty()) {
            debug.add("weather question detected, but no city/location/default weather location is available");
            return null;
        }
        try {
            notifyStatus(callback, "Search: resolving weather location " + city);
            notifyWeatherDebug(debug, "resolving location " + city + (usedDefaultLocation ? " (default weather location)" : ""));
            JSONObject geo = fetchOpenMeteoGeo(city);
            if (geo == null) {
                debug.add("Open-Meteo geocoding returned no location for " + city);
                return null;
            }
            notifyStatus(callback, "Search: fetching Open-Meteo current weather and forecast");
            WeatherReport report = fetchOpenMeteoWeather(geo);
            if (report != null) {
                String advice = buildWeatherAdviceAnswer(query, report, usedDefaultLocation);
                if (!advice.isEmpty()) report = report.withAnswerOverride(advice);
                addWeatherReportItem(report, items);
                return report;
            }
        } catch (Exception e) {
            debug.add("Open-Meteo weather failed for " + city + ": " + e.getClass().getSimpleName() + " " + shorten(e.getMessage(), 90));
        }
        return null;
    }

    private void notifyWeatherDebug(List<String> debug, String message) {
        if (debug != null && message != null && !message.trim().isEmpty()) {
            debug.add("weather: " + clean(message));
        }
    }

    private JSONObject fetchOpenMeteoGeo(String city) throws Exception {
        String url = "https://geocoding-api.open-meteo.com/v1/search?name=" +
                URLEncoder.encode(city, StandardCharsets.UTF_8.name()) +
                "&count=1&language=en&format=json";
        JSONObject root = new JSONObject(downloadText(url, "application/json,text/plain,*/*", 180000).text);
        JSONArray results = root.optJSONArray("results");
        if (results == null || results.length() == 0 || results.isNull(0)) return null;
        return results.getJSONObject(0);
    }

    private WeatherReport fetchOpenMeteoWeather(JSONObject geo) throws Exception {
        double lat = geo.optDouble("latitude", Double.NaN);
        double lon = geo.optDouble("longitude", Double.NaN);
        if (Double.isNaN(lat) || Double.isNaN(lon)) throw new IllegalStateException("missing coordinates");
        String location = clean(geo.optString("name", "") + ", " + geo.optString("country", ""));
        if (location.equals(",")) location = "selected location";

        String url = "https://api.open-meteo.com/v1/forecast" +
                "?latitude=" + URLEncoder.encode(String.valueOf(lat), StandardCharsets.UTF_8.name()) +
                "&longitude=" + URLEncoder.encode(String.valueOf(lon), StandardCharsets.UTF_8.name()) +
                "&current=" + URLEncoder.encode("temperature_2m,relative_humidity_2m,weather_code,wind_speed_10m", StandardCharsets.UTF_8.name()) +
                "&daily=" + URLEncoder.encode("weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max", StandardCharsets.UTF_8.name()) +
                "&timezone=auto&forecast_days=4";

        JSONObject root = new JSONObject(downloadText(url, "application/json,text/plain,*/*", 260000).text);
        JSONObject current = root.optJSONObject("current");
        JSONObject currentUnits = root.optJSONObject("current_units");
        JSONObject daily = root.optJSONObject("daily");
        JSONObject dailyUnits = root.optJSONObject("daily_units");

        String time = current == null ? "" : current.optString("time", "");
        String temp = valueWithUnit(current, currentUnits, "temperature_2m");
        String humidity = valueWithUnit(current, currentUnits, "relative_humidity_2m");
        String wind = valueWithUnit(current, currentUnits, "wind_speed_10m");
        int code = current == null ? Integer.MIN_VALUE : current.optInt("weather_code", Integer.MIN_VALUE);
        String condition = code == Integer.MIN_VALUE ? "" : weatherCodeToText(code);

        List<WeatherDay> days = buildDailyForecastDays(daily, dailyUnits);
        List<String> lines = new ArrayList<>();
        for (WeatherDay day : days) {
            String line = day.line();
            if (!line.isEmpty()) lines.add(line);
        }
        return new WeatherReport(location, time, temp, humidity, condition, wind, lines, days, "Open-Meteo", url, "");
    }

    private List<WeatherDay> buildDailyForecastDays(JSONObject daily, JSONObject units) {
        List<WeatherDay> out = new ArrayList<>();
        if (daily == null) return out;
        JSONArray times = daily.optJSONArray("time");
        JSONArray codes = daily.optJSONArray("weather_code");
        JSONArray highs = daily.optJSONArray("temperature_2m_max");
        JSONArray lows = daily.optJSONArray("temperature_2m_min");
        JSONArray rain = daily.optJSONArray("precipitation_probability_max");
        String highUnit = units == null ? "°C" : firstNonEmpty(units.optString("temperature_2m_max", ""), "°C");
        String lowUnit = units == null ? highUnit : firstNonEmpty(units.optString("temperature_2m_min", ""), highUnit);
        String rainUnit = units == null ? "%" : firstNonEmpty(units.optString("precipitation_probability_max", ""), "%");
        int n = times == null ? 0 : Math.min(4, times.length());
        for (int i = 0; i < n; i++) {
            String date = times.optString(i, "");
            int code = codes == null || codes.isNull(i) ? Integer.MIN_VALUE : codes.optInt(i, Integer.MIN_VALUE);
            String condition = code == Integer.MIN_VALUE ? "" : weatherCodeToText(code);
            String hi = highs == null || highs.isNull(i) ? "" : formatWeatherNumber(highs.optDouble(i, Double.NaN)) + " " + highUnit;
            String lo = lows == null || lows.isNull(i) ? "" : formatWeatherNumber(lows.optDouble(i, Double.NaN)) + " " + lowUnit;
            int probability = rain == null || rain.isNull(i) ? -1 : (int) Math.round(rain.optDouble(i, -1));
            out.add(new WeatherDay(date, code, condition, hi, lo, probability, rainUnit));
        }
        return out;
    }

    private String valueWithUnit(JSONObject object, JSONObject units, String key) {
        if (object == null || object.isNull(key)) return "";
        double v = object.optDouble(key, Double.NaN);
        String value = Double.isNaN(v) ? clean(object.optString(key, "")) : formatWeatherNumber(v);
        String unit = units == null ? "" : clean(units.optString(key, ""));
        return clean(value + (unit.isEmpty() ? "" : " " + unit));
    }

    private void addWeatherReportItem(WeatherReport report, List<SearchItem> items) {
        SearchItem item = new SearchItem("Weather forecast for " + report.location, report.evidence(), report.url, "Structured weather forecast");
        item.fetchStatus = "direct structured weather - use this before generic web snippets";
        item.finalUrl = report.url;
        item.chunks.add(new TextChunk(item, report.evidence(), 9999));
        items.add(item);
    }

    private static boolean looksMarketDataQuestion(String lower) {
        String l = clean(lower).toLowerCase(Locale.US);
        return looksEquityQuoteQuestion(l) || containsAny(l,
                "gold", "silver", "xau", "xag", "oil", "crude", "wti", "brent", "petroleum", "cl=f", "bz=f",
                "bitcoin", "btc", "ethereum", "eth",
                "eur usd", "eurusd", "euro dollar", "exchange rate", "fx rate", "currency rate");
    }

    private static boolean looksPreciousMetalPriceQuestion(String query) {
        String l = clean(query).toLowerCase(Locale.US);
        if (!containsAny(l, "gold", "silver", "xau", "xag")) return false;
        // Treat any gold/silver question mentioning price/rate/unit/currency as a metals quote task.
        // This prevents the planner from misrouting "gold price in euro per gram" into the
        // plain currency converter only because the query contains "euro".
        return containsAny(l,
                "price", "preis", "kurs", "rate", "quote", "actual", "current", "latest", "live", "today", "now",
                "euro", "eur", "€", "usd", "dollar", "per gram", "gram", "grams", "g", "/g", "ounce", "oz", "kg", "kilogram");
    }

    private static boolean looksOilPriceQuestion(String query) {
        String l = clean(query).toLowerCase(Locale.US);
        if (!containsAny(l, "oil", "crude", "wti", "brent", "petroleum", "cl=f", "bz=f")) return false;
        return containsAny(l,
                "price", "kurs", "rate", "quote", "actual", "current", "latest", "live", "today", "now",
                "compare", "compared", "versus", "vs", "against", "difference", "ratio", "increase", "decrease", "higher", "lower");
    }

    private static boolean looksMarketComparisonQuestion(String query) {
        String l = clean(query).toLowerCase(Locale.US);
        boolean comparisonWord = containsAny(l,
                "compare", "compared", "comparison", "versus", " vs ", "against", "than", "relative", "ratio", "difference", "increase", "decrease", "higher", "lower");
        if (!comparisonWord) return false;
        int assets = 0;
        if (containsAny(l, "gold", "xau")) assets++;
        if (containsAny(l, "silver", "xag")) assets++;
        if (containsAny(l, "oil", "crude", "wti", "brent", "petroleum", "cl=f", "bz=f")) assets++;
        if (containsAny(l, "bitcoin", "btc")) assets++;
        if (containsAny(l, "ethereum", "eth")) assets++;
        if (looksEquityQuoteQuestion(l)) assets++;
        return assets >= 2;
    }

    private static boolean looksWeatherQuestion(String query) {
        String l = clean(query).toLowerCase(Locale.US);
        return containsAny(l,
                "weather", "forecast", "temperature", "rain", "raining", "rainy", "showers", "snow", "wind", "humidity",
                "umbrella", "umbrell", "umberella", "umberalla", "umbrel", "storm",
                "wetter", "wettervorhersage", "temperatur", "regen", "regnet", "regnerisch", "regenschirm", "schnee", "luftfeuchtigkeit", "gewitter");
    }

    private static boolean wantsUmbrellaAdvice(String query) {
        String l = clean(query).toLowerCase(Locale.US);
        return containsAny(l, "umbrella", "umbrell", "umberella", "umberalla", "umbrel", "regenschirm") ||
                (containsAny(l, "rain", "raining", "rainy", "regen", "regnet") &&
                        containsAny(l, "should", "take", "bring", "need", "carry", "mitnehmen", "nehmen", "brauche", "brauch"));
    }

    private static String extractWeatherCity(String query, SearchOptions options) {
        String q = clean(query);
        if (q.isEmpty()) return clean(options == null ? "" : options.defaultWeatherLocation);
        String best = "";
        Matcher m = Pattern.compile("(?iu)\\b(?:in|at|near|around|für|fur|von|bei|im)\\s+([\\p{L}][\\p{L} .'-]{1,70})").matcher(q);
        while (m.find()) best = m.group(1);
        if (best.isEmpty()) {
            Matcher forCity = Pattern.compile("(?iu)\\b(?:weather|forecast|temperature|rain|snow|wind|humidity|wetter|wettervorhersage|temperatur|regen|schnee)\\s+(?:for\\s+)?([\\p{L}][\\p{L} .'-]{1,70})").matcher(q);
            while (forCity.find()) best = forCity.group(1);
        }
        if (best.isEmpty()) {
            best = q.replaceAll("(?iu)\\b(weather|forecast|temperature|rain|raining|rainy|showers|snow|wind|humidity|umbrella|umbrell|umberella|umberalla|umbrel|storm|what|is|the|today|tomorrow|now|current|latest|please|show|tell|me|should|i|we|you|take|bring|need|carry|an|a|for|wetter|wettervorhersage|temperatur|regen|regnet|regnerisch|regenschirm|schnee|luftfeuchtigkeit|gewitter|heute|morgen|aktuell|bitte|soll|sollen|ich|wir|mitnehmen|nehmen|brauche|einen|eine)\\b", " ");
        }
        best = best.replaceAll("(?iu)\\b(today|tomorrow|now|current|latest|this|week|weekend|morning|afternoon|evening|tonight|heute|morgen|aktuell|woche|wochenende|abend|nacht)\\b", " ");
        best = best.replaceAll("[?!.:,;]+", " ");
        best = clean(best);
        if (isGenericWeatherResidue(best)) {
            return clean(options == null ? "" : options.defaultWeatherLocation);
        }
        if (best.equalsIgnoreCase("wien")) return "Vienna";
        if (best.length() > 70) best = best.substring(0, 70).trim();
        return best;
    }

    private static boolean isGenericWeatherResidue(String text) {
        String l = clean(text).toLowerCase(Locale.US);
        if (l.isEmpty()) return true;
        return containsAny(l, "should take", "take", "bring", "need", "umbrella", "umberalla", "umberella", "umbrell") && l.length() < 30;
    }

    private String buildWeatherAdviceAnswer(String query, WeatherReport report, boolean usedDefaultLocation) {
        if (report == null || !wantsUmbrellaAdvice(query)) return "";
        boolean tomorrow = containsAny(clean(query).toLowerCase(Locale.US), "tomorrow", "morgen");
        int index = tomorrow ? 1 : 0;
        if (report.forecastDays == null || report.forecastDays.size() <= index) return "";
        WeatherDay day = report.forecastDays.get(index);
        boolean wetCode = isWetWeatherCode(day.code);
        int probability = day.precipitationProbability;

        String verdict;
        if (wetCode || probability >= 40) {
            verdict = "Yes, take an umbrella";
        } else if (probability >= 20) {
            verdict = "A small umbrella is a good idea";
        } else if (probability >= 0) {
            verdict = "Probably no umbrella needed";
        } else {
            verdict = wetCode ? "Yes, take an umbrella" : "Probably no umbrella needed";
        }

        StringBuilder a = new StringBuilder();
        a.append(verdict).append(" ").append(tomorrow ? "tomorrow" : "today").append(" in ").append(report.location).append(".");
        if (!day.date.isEmpty()) a.append(" Date: ").append(day.date).append(".");
        if (!day.condition.isEmpty()) a.append(" Forecast: ").append(day.condition).append(".");
        if (probability >= 0) a.append(" Precipitation probability: ").append(probability).append(" ").append(day.precipitationUnit).append(".");
        if (!day.high.isEmpty() || !day.low.isEmpty()) a.append(" Temperature: high ").append(day.high).append(", low ").append(day.low).append(".");
        if (usedDefaultLocation) a.append(" I used the default weather location from Settings; change it there if needed.");
        if (!report.provider.isEmpty()) a.append(" Source: ").append(report.provider).append(".");
        return clean(a.toString());
    }

    private static boolean isWetWeatherCode(int code) {
        return (code >= 51 && code <= 67) || (code >= 80 && code <= 82) || code == 95 || code == 96 || code == 99;
    }

    private static String weatherCodeToText(int code) {
        switch (code) {
            case 0: return "clear sky";
            case 1: return "mainly clear";
            case 2: return "partly cloudy";
            case 3: return "overcast";
            case 45: return "fog";
            case 48: return "depositing rime fog";
            case 51: return "light drizzle";
            case 53: return "moderate drizzle";
            case 55: return "dense drizzle";
            case 56: return "light freezing drizzle";
            case 57: return "dense freezing drizzle";
            case 61: return "slight rain";
            case 63: return "moderate rain";
            case 65: return "heavy rain";
            case 66: return "light freezing rain";
            case 67: return "heavy freezing rain";
            case 71: return "slight snow";
            case 73: return "moderate snow";
            case 75: return "heavy snow";
            case 77: return "snow grains";
            case 80: return "slight rain showers";
            case 81: return "moderate rain showers";
            case 82: return "violent rain showers";
            case 85: return "slight snow showers";
            case 86: return "heavy snow showers";
            case 95: return "thunderstorm";
            case 96: return "thunderstorm with slight hail";
            case 99: return "thunderstorm with heavy hail";
            default: return "weather code " + code;
        }
    }

    private static String formatWeatherNumber(double v) {
        if (Double.isNaN(v)) return "";
        if (Math.abs(v - Math.rint(v)) < 0.05) return String.format(Locale.US, "%.0f", v);
        return String.format(Locale.US, "%.1f", v);
    }

    private static boolean looksCurrencyConversionQuestion(String query) {
        String l = clean(query).toLowerCase(Locale.US);
        if (looksPreciousMetalPriceQuestion(query)) return false;
        CurrencyRequest req = extractCurrencyRequest(query);
        if (req != null) return true;
        return containsAny(l, "convert", "conversion", "exchange", "how much", "worth", "in ", " to ", " into ", "umrechnen", "wechselkurs")
                && findCurrencyMentions(query).size() >= 2;
    }

    private CurrencyConversion tryAddCurrencyConversion(String query, List<SearchItem> items, List<String> debug, StatusCallback callback) {
        CurrencyRequest request = extractCurrencyRequest(query);
        if (request == null) {
            debug.add("currency tool selected but could not parse amount/source/target currency");
            return null;
        }
        if (request.fromCurrency.equals(request.toCurrency)) {
            CurrencyConversion same = new CurrencyConversion(request, 1.0, "", "local currency calculator", "https://frankfurter.dev/");
            addCurrencyConversionItem(same, items);
            return same;
        }
        try {
            notifyStatus(callback, "Search: fetching Frankfurter FX rate " + request.fromCurrency + " → " + request.toCurrency);
            FxRate fx = fetchFrankfurterRate(request.fromCurrency, request.toCurrency);
            CurrencyConversion conversion = new CurrencyConversion(request, fx.rate, fx.date, fx.provider, "https://frankfurter.dev/");
            addCurrencyConversionItem(conversion, items);
            return conversion;
        } catch (Exception e) {
            debug.add("Frankfurter currency conversion failed " + request.fromCurrency + "→" + request.toCurrency + ": " + e.getClass().getSimpleName() + " " + shorten(e.getMessage(), 90));
            return null;
        }
    }

    private void addCurrencyConversionItem(CurrencyConversion conversion, List<SearchItem> items) {
        SearchItem item = new SearchItem(
                "Currency conversion " + conversion.request.fromCurrency + " to " + conversion.request.toCurrency,
                conversion.evidence(),
                conversion.url,
                "Structured currency conversion"
        );
        item.fetchStatus = "direct structured FX conversion - use this before news snippets";
        item.finalUrl = conversion.url;
        item.chunks.add(new TextChunk(item, conversion.evidence(), 9999));
        items.add(item);
    }

    private static CurrencyRequest extractCurrencyRequest(String query) {
        String q = clean(query);
        if (q.isEmpty()) return null;
        List<CurrencyMention> mentions = findCurrencyMentions(q);
        if (mentions.size() < 2) return null;
        AmountMatch amount = parseFirstAmount(q);
        int sourceIndex = -1;
        if (amount != null) {
            int pivot = amount.end;
            int bestDistance = Integer.MAX_VALUE;
            for (int i = 0; i < mentions.size(); i++) {
                CurrencyMention m = mentions.get(i);
                int distance;
                if (m.start >= amount.start) {
                    distance = Math.abs(m.start - pivot);
                } else {
                    distance = Math.abs(amount.start - m.end) + 6;
                }
                if (distance < bestDistance) {
                    bestDistance = distance;
                    sourceIndex = i;
                }
            }
        }
        if (sourceIndex < 0) sourceIndex = 0;
        CurrencyMention source = mentions.get(sourceIndex);
        CurrencyMention target = null;
        for (int i = sourceIndex + 1; i < mentions.size(); i++) {
            if (!mentions.get(i).code.equals(source.code)) {
                target = mentions.get(i);
                break;
            }
        }
        if (target == null) {
            for (int i = 0; i < mentions.size(); i++) {
                if (i != sourceIndex && !mentions.get(i).code.equals(source.code)) {
                    target = mentions.get(i);
                    break;
                }
            }
        }
        if (target == null) return null;
        double value = amount == null ? 1.0 : amount.value;
        String valueText = amount == null ? "1" : amount.text;
        return new CurrencyRequest(value, valueText, source.code, target.code, source.name, target.name);
    }

    private static class AmountMatch {
        final double value;
        final String text;
        final int start;
        final int end;

        AmountMatch(double value, String text, int start, int end) {
            this.value = value;
            this.text = clean(text);
            this.start = start;
            this.end = end;
        }
    }

    private static AmountMatch parseFirstAmount(String query) {
        String q = query == null ? "" : query;
        Matcher m = Pattern.compile("(?<![0-9])([0-9]{1,12}(?:[.,][0-9]{1,6})?)(?![0-9])").matcher(q);
        while (m.find()) {
            String raw = m.group(1);
            double value = parseFlexibleDouble(raw);
            if (!Double.isNaN(value)) return new AmountMatch(value, raw, m.start(1), m.end(1));
        }
        return null;
    }

    private static List<CurrencyMention> findCurrencyMentions(String query) {
        String q = clean(query).toLowerCase(Locale.US);
        List<CurrencyMention> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String[] def : currencyAliasDefinitions()) {
            String code = def[0];
            String name = def[1];
            for (int i = 2; i < def.length; i++) {
                String alias = def[i].toLowerCase(Locale.US);
                if (alias.isEmpty()) continue;
                Pattern pattern;
                if (alias.matches(".*[\\p{L}\\p{N}].*")) {
                    pattern = Pattern.compile("(?iu)(?<![\\p{L}\\p{N}])" + Pattern.quote(alias) + "(?![\\p{L}\\p{N}])");
                } else {
                    pattern = Pattern.compile(Pattern.quote(alias));
                }
                Matcher m = pattern.matcher(q);
                while (m.find()) {
                    String key = code + ":" + m.start() + ":" + m.end();
                    if (seen.add(key)) out.add(new CurrencyMention(code, name, m.start(), m.end()));
                }
            }
        }
        Collections.sort(out, new Comparator<CurrencyMention>() {
            @Override
            public int compare(CurrencyMention a, CurrencyMention b) {
                if (a.start != b.start) return a.start - b.start;
                return (b.end - b.start) - (a.end - a.start);
            }
        });
        // Remove shorter aliases at the same position for the same currency, e.g. "euro" inside "euros".
        List<CurrencyMention> compact = new ArrayList<>();
        for (CurrencyMention m : out) {
            boolean covered = false;
            for (CurrencyMention existing : compact) {
                if (existing.code.equals(m.code) && existing.start <= m.start && existing.end >= m.end) {
                    covered = true;
                    break;
                }
            }
            if (!covered) compact.add(m);
        }
        return compact;
    }

    private static String[][] currencyAliasDefinitions() {
        return new String[][]{
                {"EUR", "euro", "€", "eur", "euro", "euros"},
                {"CZK", "Czech koruna", "czk", "kč", "kc", "koruna", "koruny", "czech koruna", "czech korunas", "czech crown", "czech crowns", "czech money", "czeck money", "czeck crown", "czeck crowns", "czech currency", "tschechische krone", "tschechische kronen", "tschechien krone"},
                {"USD", "US dollar", "$", "usd", "dollar", "dollars", "us dollar", "us dollars", "american dollar"},
                {"GBP", "British pound", "£", "gbp", "pound", "pounds", "british pound", "british pounds", "pound sterling"},
                {"CHF", "Swiss franc", "chf", "swiss franc", "swiss francs", "franken"},
                {"PLN", "Polish zloty", "pln", "zloty", "zł", "polish zloty", "polish money"},
                {"HUF", "Hungarian forint", "huf", "forint", "hungarian forint", "hungarian money"},
                {"DKK", "Danish krone", "dkk", "danish krone", "danish kroner"},
                {"NOK", "Norwegian krone", "nok", "norwegian krone", "norwegian kroner"},
                {"SEK", "Swedish krona", "sek", "swedish krona", "swedish kronor"},
                {"RON", "Romanian leu", "ron", "lei", "romanian leu"},
                {"BGN", "Bulgarian lev", "bgn", "lev", "bulgarian lev"},
                {"TRY", "Turkish lira", "turkish lira", "turkish liras"},
                {"JPY", "Japanese yen", "jpy", "yen", "japanese yen", "¥"},
                {"CAD", "Canadian dollar", "cad", "canadian dollar", "canadian dollars"},
                {"AUD", "Australian dollar", "aud", "australian dollar", "australian dollars"},
                {"NZD", "New Zealand dollar", "nzd", "new zealand dollar"},
                {"MXN", "Mexican peso", "mxn", "mexican peso", "mexican pesos"},
                {"BRL", "Brazilian real", "brl", "brazilian real"},
                {"INR", "Indian rupee", "inr", "rupee", "rupees", "indian rupee"},
                {"CNY", "Chinese yuan", "cny", "yuan", "renminbi", "rmb", "chinese yuan"},
                {"ZAR", "South African rand", "zar", "rand", "south african rand"}
        };
    }

    private static boolean looksCalculatorQuestion(String query) {
        String l = clean(query).toLowerCase(Locale.US);
        if (looksCurrencyConversionQuestion(l) || looksWeatherQuestion(l) || looksMarketDataQuestion(l)) return false;
        if (!l.matches(".*[0-9].*[+\\-*/x×÷].*[0-9].*")) return false;
        return containsAny(l, "calculate", "calculator", "how much", "what is", "compute", "+", "-", "*", "/", "x", "×", "÷");
    }

    private CalculationResult tryAddCalculation(String query, List<SearchItem> items, List<String> debug, StatusCallback callback) {
        String expression = extractSafeArithmeticExpression(query);
        if (expression.isEmpty()) {
            debug.add("calculator selected but no safe arithmetic expression was found");
            return null;
        }
        try {
            notifyStatus(callback, "Agent: calculating " + shorten(expression, 50));
            double value = new SafeExpressionParser(expression).parse();
            CalculationResult result = new CalculationResult(expression, value);
            addCalculationItem(result, items);
            return result;
        } catch (Exception e) {
            debug.add("calculator failed for expression " + expression + ": " + e.getClass().getSimpleName() + " " + shorten(e.getMessage(), 70));
            return null;
        }
    }

    private void addCalculationItem(CalculationResult result, List<SearchItem> items) {
        SearchItem item = new SearchItem("Calculator result", result.evidence(), "", "Structured calculator");
        item.fetchStatus = "direct local calculator - no web needed";
        item.chunks.add(new TextChunk(item, result.evidence(), 9999));
        items.add(item);
    }

    private static String extractSafeArithmeticExpression(String query) {
        String q = clean(query).toLowerCase(Locale.US)
                .replace('×', '*')
                .replace('÷', '/')
                .replaceAll("(?i)\\bx\\b", "*")
                .replace(',', '.');
        q = q.replaceAll("[^0-9+\\-*/(). ]", " ");
        q = q.replaceAll("\\s+", "").trim();
        if (q.length() > 80) q = q.substring(0, 80);
        if (!q.matches("[0-9+\\-*/().]+")) return "";
        if (!q.matches(".*[+\\-*/].*")) return "";
        return q;
    }

    private static class SafeExpressionParser {
        private final String s;
        private int pos = 0;

        SafeExpressionParser(String s) { this.s = s == null ? "" : s; }

        double parse() {
            double value = parseExpression();
            if (pos != s.length()) throw new IllegalArgumentException("unexpected character at " + pos);
            return value;
        }

        private double parseExpression() {
            double value = parseTerm();
            while (pos < s.length()) {
                char op = s.charAt(pos);
                if (op != '+' && op != '-') break;
                pos++;
                double rhs = parseTerm();
                value = op == '+' ? value + rhs : value - rhs;
            }
            return value;
        }

        private double parseTerm() {
            double value = parseFactor();
            while (pos < s.length()) {
                char op = s.charAt(pos);
                if (op != '*' && op != '/') break;
                pos++;
                double rhs = parseFactor();
                if (op == '/' && Math.abs(rhs) < 1e-12) throw new ArithmeticException("division by zero");
                value = op == '*' ? value * rhs : value / rhs;
            }
            return value;
        }

        private double parseFactor() {
            if (pos >= s.length()) throw new IllegalArgumentException("missing number");
            char ch = s.charAt(pos);
            if (ch == '+') { pos++; return parseFactor(); }
            if (ch == '-') { pos++; return -parseFactor(); }
            if (ch == '(') {
                pos++;
                double value = parseExpression();
                if (pos >= s.length() || s.charAt(pos) != ')') throw new IllegalArgumentException("missing )");
                pos++;
                return value;
            }
            int start = pos;
            while (pos < s.length() && (Character.isDigit(s.charAt(pos)) || s.charAt(pos) == '.')) pos++;
            if (start == pos) throw new IllegalArgumentException("expected number");
            return Double.parseDouble(s.substring(start, pos));
        }
    }

    private MarketQuote tryAddMarketComparisonQuote(String query, List<SearchItem> items, List<String> debug, StatusCallback callback) {
        if (!looksMarketComparisonQuestion(query)) return null;
        String lower = clean(query).toLowerCase(Locale.US);
        List<MarketQuote> quotes = new ArrayList<>();

        if (containsAny(lower, "oil", "crude", "wti", "petroleum", "cl=f") || (containsAny(lower, "oil", "crude") && !containsAny(lower, "brent"))) {
            MarketQuote oil = fetchFirstStructuredQuote("WTI crude oil price", new String[]{"CL=F"}, new String[]{"cl.f", "d:cl.f"}, debug);
            if (oil != null) quotes.add(withUnitHint(oil, "per barrel"));
        }
        if (containsAny(lower, "brent", "bz=f")) {
            MarketQuote brent = fetchFirstStructuredQuote("Brent crude oil price", new String[]{"BZ=F"}, new String[]{"bz.f", "d:bz.f"}, debug);
            if (brent != null) quotes.add(withUnitHint(brent, "per barrel"));
        }
        if (containsAny(lower, "gold", "xau")) {
            MarketQuote gold = fetchFirstStructuredQuote("Gold price", new String[]{"XAUUSD=X", "GC=F"}, new String[]{"xauusd", "d:xauusd", "gc.f"}, debug);
            if (gold != null) quotes.add(withUnitHint(gold, "per troy oz"));
        }
        if (containsAny(lower, "silver", "xag")) {
            MarketQuote silver = fetchFirstStructuredQuote("Silver price", new String[]{"XAGUSD=X", "SI=F"}, new String[]{"xagusd", "d:xagusd", "si.f"}, debug);
            if (silver != null) quotes.add(withUnitHint(silver, "per troy oz"));
        }
        if (containsAny(lower, "bitcoin", "btc")) {
            MarketQuote btc = fetchFirstStructuredQuote("Bitcoin price", new String[]{"BTC-USD"}, new String[]{"btcusd"}, debug);
            if (btc != null) quotes.add(btc);
        }
        if (containsAny(lower, "ethereum", "eth")) {
            MarketQuote eth = fetchFirstStructuredQuote("Ethereum price", new String[]{"ETH-USD"}, new String[]{"ethusd"}, debug);
            if (eth != null) quotes.add(eth);
        }

        if (quotes.size() < 2) {
            debug.add("market comparison requested, but fewer than two structured asset quotes were available");
            return null;
        }

        MarketQuote combined = buildMarketComparisonQuote(query, quotes);
        addMarketQuoteItem(combined, items);
        return combined;
    }

    private MarketQuote withUnitHint(MarketQuote quote, String unitHint) {
        if (quote == null) return null;
        String extra = quote.extra;
        if (!clean(unitHint).isEmpty() && !extra.toLowerCase(Locale.US).contains(unitHint.toLowerCase(Locale.US))) {
            extra = clean(extra + " Unit: " + unitHint + ".");
        }
        return new MarketQuote(quote.label, quote.price, quote.currency, quote.timestamp, quote.provider, quote.url, extra, quote.answerOverride);
    }

    private MarketQuote fetchFirstStructuredQuote(String label, String[] yahooSymbols, String[] stooqSymbols, List<String> debug) {
        for (String ys : yahooSymbols) {
            try {
                MarketQuote q = fetchYahooQuote(label, ys);
                if (q != null && !q.price.isEmpty()) return q;
            } catch (Exception e) {
                debug.add("Yahoo quote failed for " + ys + ": " + e.getClass().getSimpleName() + " " + shorten(e.getMessage(), 70));
            }
        }
        for (String ss : stooqSymbols) {
            try {
                MarketQuote q = fetchStooqCsvQuote(label, ss);
                if (q != null && !q.price.isEmpty()) return q;
            } catch (Exception e) {
                debug.add("Stooq quote failed for " + ss + ": " + e.getClass().getSimpleName() + " " + shorten(e.getMessage(), 70));
            }
        }
        return null;
    }

    private MarketQuote buildMarketComparisonQuote(String query, List<MarketQuote> quotes) {
        MarketQuote first = quotes.get(0);
        MarketQuote second = quotes.get(1);
        double firstPrice = parseFlexibleDouble(first.price);
        double secondPrice = parseFlexibleDouble(second.price);
        String firstCurrency = first.currency.isEmpty() ? "USD" : first.currency;
        String secondCurrency = second.currency.isEmpty() ? "USD" : second.currency;
        String provider = joinProviders(quotes);
        String timestamp = latestTimestamp(quotes);
        StringBuilder answer = new StringBuilder();
        answer.append("Current market comparison:\n");
        for (MarketQuote q : quotes) {
            answer.append("- ").append(cleanAssetLabel(q.label)).append(": ").append(q.price);
            if (!q.currency.isEmpty()) answer.append(" ").append(q.currency);
            String unit = unitHintFromQuote(q);
            if (!unit.isEmpty()) answer.append(" ").append(unit);
            if (!q.timestamp.isEmpty()) answer.append(" (latest: ").append(q.timestamp).append(")");
            answer.append("\n");
        }
        if (!Double.isNaN(firstPrice) && firstPrice > 0 && !Double.isNaN(secondPrice) && secondPrice > 0 && firstCurrency.equalsIgnoreCase(secondCurrency)) {
            double ratio = secondPrice / firstPrice;
            double firstAsPctSecond = firstPrice / secondPrice * 100.0;
            double firstNeedsPct = (secondPrice / firstPrice - 1.0) * 100.0;
            answer.append("\nUsing the quoted market units only, ")
                    .append(cleanAssetLabel(second.label)).append(" is about ").append(formatRatio(ratio)).append("× ")
                    .append(cleanAssetLabel(first.label)).append(". ")
                    .append(cleanAssetLabel(first.label)).append(" is about ").append(formatPercent(firstAsPctSecond)).append(" of ")
                    .append(cleanAssetLabel(second.label)).append(". ");
            if (containsAny(clean(query).toLowerCase(Locale.US), "increase", "higher", "match")) {
                answer.append(cleanAssetLabel(first.label)).append(" would need to increase by about ")
                        .append(formatPercent(firstNeedsPct)).append(" to match the quoted ")
                        .append(cleanAssetLabel(second.label)).append(" price. ");
            }
        }
        answer.append("\nNote: this is a nominal quote comparison, not a like-for-like physical unit comparison. Oil is quoted per barrel, while gold/silver are usually quoted per troy ounce. Market data may be delayed.");
        String evidence = "Compared structured market quotes for " + quoteLabels(quotes) + ". " + answer.toString().replace('\n', ' ');
        return new MarketQuote("Market comparison", "", "", timestamp, provider, first.url, evidence, answer.toString());
    }

    private static String cleanAssetLabel(String label) {
        String out = clean(label).replaceAll("\\s*\\([^)]*\\)", "").trim();
        if (out.toLowerCase(Locale.US).endsWith(" price")) out = out.substring(0, out.length() - 6).trim();
        return out;
    }

    private static String unitHintFromQuote(MarketQuote q) {
        String e = clean(q.extra).toLowerCase(Locale.US);
        if (e.contains("per barrel")) return "per barrel";
        if (e.contains("per troy oz")) return "per troy oz";
        return "";
    }

    private static String joinProviders(List<MarketQuote> quotes) {
        LinkedHashSet<String> providers = new LinkedHashSet<>();
        for (MarketQuote q : quotes) if (!q.provider.isEmpty()) providers.add(q.provider);
        if (providers.isEmpty()) return "structured market APIs";
        return String.join(" + ", providers);
    }

    private static String latestTimestamp(List<MarketQuote> quotes) {
        for (MarketQuote q : quotes) if (!q.timestamp.isEmpty()) return q.timestamp;
        return "";
    }

    private static String quoteLabels(List<MarketQuote> quotes) {
        List<String> labels = new ArrayList<>();
        for (MarketQuote q : quotes) labels.add(cleanAssetLabel(q.label));
        return String.join(" and ", labels);
    }

    private static String formatRatio(double v) {
        if (Double.isNaN(v)) return "";
        if (v >= 100) return String.format(Locale.US, "%.0f", v);
        if (v >= 10) return String.format(Locale.US, "%.1f", v);
        return String.format(Locale.US, "%.2f", v);
    }

    private static String formatPercent(double v) {
        if (Double.isNaN(v)) return "";
        if (Math.abs(v) >= 100) return String.format(Locale.US, "%.0f%%", v);
        if (Math.abs(v) >= 10) return String.format(Locale.US, "%.1f%%", v);
        return String.format(Locale.US, "%.2f%%", v);
    }

    private MarketQuote tryAddMarketQuote(String query, List<SearchItem> items, List<String> debug, StatusCallback callback) {
        String lower = query.toLowerCase(Locale.US);
        MarketQuote comparison = tryAddMarketComparisonQuote(query, items, debug, callback);
        if (comparison != null) return comparison;
        String[] yahooSymbols;
        String[] stooqSymbols;
        String label;

        if (containsAny(lower, "gold", "xau", "xauusd")) {
            // XAUUSD=X is spot gold if Yahoo serves it; GC=F is COMEX futures fallback.
            yahooSymbols = new String[]{"XAUUSD=X", "GC=F"};
            stooqSymbols = new String[]{"xauusd", "d:xauusd", "gc.f"};
            label = "Gold price";
        } else if (containsAny(lower, "silver", "xag", "xagusd")) {
            yahooSymbols = new String[]{"XAGUSD=X", "SI=F"};
            stooqSymbols = new String[]{"xagusd", "d:xagusd", "si.f"};
            label = "Silver price";
        } else if (containsAny(lower, "brent", "bz=f")) {
            yahooSymbols = new String[]{"BZ=F"};
            stooqSymbols = new String[]{"bz.f", "d:bz.f"};
            label = "Brent crude oil price";
        } else if (containsAny(lower, "oil", "crude", "wti", "petroleum", "cl=f")) {
            yahooSymbols = new String[]{"CL=F"};
            stooqSymbols = new String[]{"cl.f", "d:cl.f"};
            label = "WTI crude oil price";
        } else if (containsAny(lower, "bitcoin", "btc", "btcusd")) {
            yahooSymbols = new String[]{"BTC-USD"};
            stooqSymbols = new String[]{"btcusd"};
            label = "Bitcoin price";
        } else if (containsAny(lower, "ethereum", "eth", "ethusd")) {
            yahooSymbols = new String[]{"ETH-USD"};
            stooqSymbols = new String[]{"ethusd"};
            label = "Ethereum price";
        } else if (containsAny(lower, "eur usd", "eurusd", "euro dollar")) {
            yahooSymbols = new String[]{"EURUSD=X"};
            stooqSymbols = new String[]{"eurusd", "d:eurusd"};
            label = "EUR/USD exchange rate";
        } else {
            MarketQuote stockQuote = tryAddEquityQuote(query, items, debug);
            if (stockQuote != null) return stockQuote;
            return null;
        }

        // 1) Yahoo chart JSON usually works better on Android than scraping finance pages.
        for (String ys : yahooSymbols) {
            try {
                MarketQuote q = fetchYahooQuote(label, ys);
                if (q != null && !q.price.isEmpty()) {
                    MarketQuote converted = maybeConvertPreciousMetalQuote(query, q, label, debug, callback);
                    if (converted != null) q = converted;
                    if (label.toLowerCase(Locale.US).contains("oil")) q = withUnitHint(q, "per barrel");
                    addMarketQuoteItem(q, items);
                    return q;
                }
            } catch (Exception e) {
                debug.add("Yahoo quote failed for " + ys + ": " + e.getClass().getSimpleName() + " " + shorten(e.getMessage(), 70));
            }
        }

        // 2) Stooq CSV fallback. It sometimes requires d: prefix depending on symbol/data server.
        for (String ss : stooqSymbols) {
            try {
                MarketQuote q = fetchStooqCsvQuote(label, ss);
                if (q != null && !q.price.isEmpty()) {
                    MarketQuote converted = maybeConvertPreciousMetalQuote(query, q, label, debug, callback);
                    if (converted != null) q = converted;
                    if (label.toLowerCase(Locale.US).contains("oil")) q = withUnitHint(q, "per barrel");
                    addMarketQuoteItem(q, items);
                    return q;
                }
            } catch (Exception e) {
                debug.add("Stooq quote failed for " + ss + ": " + e.getClass().getSimpleName() + " " + shorten(e.getMessage(), 70));
            }
        }

        debug.add("structured market quote unavailable; falling back to web snippets");
        return null;
    }


    private MarketQuote maybeConvertPreciousMetalQuote(String query, MarketQuote baseQuote, String metalLabel, List<String> debug, StatusCallback callback) {
        if (baseQuote == null) return null;
        String targetCurrency = requestedCurrency(query);
        String targetUnit = requestedPreciousMetalUnit(query);
        boolean requestedConversion = !targetCurrency.isEmpty() || !targetUnit.isEmpty();
        if (!requestedConversion) return null;

        String sourceCurrency = baseQuote.currency.isEmpty() ? "USD" : baseQuote.currency.toUpperCase(Locale.US);
        if (targetCurrency.isEmpty()) targetCurrency = sourceCurrency;
        if (targetUnit.isEmpty()) targetUnit = "troy ounce";

        double sourcePricePerTroyOunce = parseFlexibleDouble(baseQuote.price);
        if (Double.isNaN(sourcePricePerTroyOunce) || sourcePricePerTroyOunce <= 0) {
            debug.add("precious-metal conversion skipped: base quote was not numeric");
            return null;
        }

        double fx = 1.0;
        String fxDate = "";
        String fxProvider = "";
        if (!sourceCurrency.equalsIgnoreCase(targetCurrency)) {
            try {
                notifyStatus(callback, "Search: fetching Frankfurter FX rate " + sourceCurrency + " → " + targetCurrency);
                FxRate rate = fetchFrankfurterRate(sourceCurrency, targetCurrency);
                fx = rate.rate;
                fxDate = rate.date;
                fxProvider = rate.provider;
            } catch (Exception e) {
                debug.add("Frankfurter FX conversion failed " + sourceCurrency + "→" + targetCurrency + ": " + e.getClass().getSimpleName() + " " + shorten(e.getMessage(), 80));
                return null;
            }
        }

        double convertedPerTargetUnit = sourcePricePerTroyOunce * fx / gramsPerRequestedUnit(targetUnit);
        String unitLabel = preciousMetalUnitLabel(targetUnit);
        String currencyUnit = targetCurrency + "/" + unitLabel;
        String convertedPrice = formatConvertedPrice(convertedPerTargetUnit, targetCurrency, unitLabel);
        String baseUnitPrice = formatPrice(sourcePricePerTroyOunce) + " " + sourceCurrency + "/troy oz";
        String fxText = sourceCurrency.equalsIgnoreCase(targetCurrency)
                ? "no FX conversion needed"
                : "FX " + sourceCurrency + "→" + targetCurrency + " = " + formatFxRate(fx) + (fxDate.isEmpty() ? "" : " on " + fxDate);
        String formula = preciousMetalFormula(baseUnitPrice, fx, targetUnit);
        String provider = baseQuote.provider + (fxProvider.isEmpty() ? "" : " + " + fxProvider);
        String extra = clean("Converted from a troy-ounce metal quote. 1 troy ounce = 31.1034768 g. " + fxText + ". Formula: " + formula + ". " + baseQuote.extra);
        String answer = metalLabel + ": about " + convertedPrice + " " + currencyUnit +
                (baseQuote.timestamp.isEmpty() ? "" : " (latest available metal quote: " + baseQuote.timestamp + ")") +
                (fxDate.isEmpty() ? "" : ". FX date: " + fxDate) +
                ". Calculation: " + formula + ". Source: " + provider + ". Market/FX data may be delayed.";
        return new MarketQuote(metalLabel + " per " + unitLabel, convertedPrice, currencyUnit, baseQuote.timestamp, provider, baseQuote.url, extra, answer);
    }

    private static class FxRate {
        final double rate;
        final String date;
        final String provider;

        FxRate(double rate, String date, String provider) {
            this.rate = rate;
            this.date = clean(date);
            this.provider = clean(provider);
        }
    }

    private FxRate fetchFrankfurterRate(String from, String to) throws Exception {
        String source = clean(from).toUpperCase(Locale.US);
        String target = clean(to).toUpperCase(Locale.US);
        if (source.equals(target)) return new FxRate(1.0, "", "Frankfurter FX API");

        // Frankfurter v2 uses `from` and `to` as DATE RANGE parameters on /v2/rates.
        // Passing `from=USD&to=EUR` causes HTTP 422 "invalid date".
        // Correct v2 single-pair endpoint: /v2/rate/{base}/{quote}.
        String encSource = URLEncoder.encode(source, StandardCharsets.UTF_8.name());
        String encTarget = URLEncoder.encode(target, StandardCharsets.UTF_8.name());
        List<String> urls = new ArrayList<>();
        urls.add("https://api.frankfurter.dev/v2/rate/" + encSource + "/" + encTarget);
        urls.add("https://api.frankfurter.dev/v2/rates?base=" + encSource + "&quotes=" + encTarget);
        // Backward-compatible fallback because the project docs say v1 remains available.
        urls.add("https://api.frankfurter.dev/v1/latest?from=" + encSource + "&to=" + encTarget);
        urls.add("https://api.frankfurter.app/latest?from=" + encSource + "&to=" + encTarget);

        Exception last = null;
        for (String url : urls) {
            try {
                String text = downloadText(url, "application/json,text/plain,*/*", 120000).text;
                FxRate parsed = parseFrankfurterRate(text, source, target);
                if (parsed != null && parsed.rate > 0) return parsed;
                last = new IllegalStateException("missing FX rate in Frankfurter response from " + url);
            } catch (Exception e) {
                last = e;
            }
        }
        if (last != null) throw last;
        throw new IllegalStateException("missing FX rate for " + source + "→" + target);
    }

    private FxRate parseFrankfurterRate(String text, String source, String target) throws Exception {
        String body = clean(text);
        if (body.isEmpty()) throw new IllegalStateException("empty Frankfurter response");

        // v2 /rate/{base}/{quote}: {"date":"...","base":"USD","quote":"EUR","rate":0.85}
        if (body.startsWith("{")) {
            JSONObject root = new JSONObject(body);
            double directRate = root.optDouble("rate", Double.NaN);
            String quote = root.optString("quote", "").toUpperCase(Locale.US);
            if (!Double.isNaN(directRate) && directRate > 0 && (quote.isEmpty() || quote.equals(target))) {
                return new FxRate(directRate, root.optString("date", ""), "Frankfurter FX API");
            }

            // v1 fallback: {"amount":1,"base":"USD","date":"...","rates":{"EUR":0.85}}
            JSONObject ratesObject = root.optJSONObject("rates");
            if (ratesObject != null && !ratesObject.isNull(target)) {
                double value = ratesObject.optDouble(target, Double.NaN);
                if (!Double.isNaN(value) && value > 0) {
                    return new FxRate(value, root.optString("date", ""), "Frankfurter FX API");
                }
            }
            throw new IllegalStateException("Frankfurter response did not contain " + source + "→" + target + " rate");
        }

        // v2 /rates?base=USD&quotes=EUR returns an array of pair records.
        // Example: [{"date":"2024-01-15","base":"USD","quote":"EUR","rate":0.91}]
        if (body.startsWith("[")) {
            JSONArray rows = new JSONArray(body);
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row == null) continue;
                String base = row.optString("base", "").toUpperCase(Locale.US);
                String quote = row.optString("quote", "").toUpperCase(Locale.US);
                if ((!base.isEmpty() && !base.equals(source)) || (!quote.isEmpty() && !quote.equals(target))) continue;
                double value = row.optDouble("rate", Double.NaN);
                if (!Double.isNaN(value) && value > 0) {
                    return new FxRate(value, row.optString("date", ""), "Frankfurter FX API");
                }
            }
            throw new IllegalStateException("Frankfurter array response did not contain " + source + "→" + target + " rate");
        }

        throw new IllegalStateException("unexpected Frankfurter response: " + shorten(body, 120));
    }

    private static String requestedCurrency(String query) {
        String l = clean(query).toLowerCase(Locale.US);
        if (containsAny(l, " euro", " euros", " eur", "€", "in euro", "in eur")) return "EUR";
        if (containsAny(l, " dollar", " dollars", " usd", "$", "in usd")) return "USD";
        if (containsAny(l, " pound", " pounds", " gbp", "£")) return "GBP";
        if (containsAny(l, " chf", "swiss franc")) return "CHF";
        return "";
    }

    private static String requestedPreciousMetalUnit(String query) {
        String l = clean(query).toLowerCase(Locale.US);
        if (containsAny(l, " per gram", " gram", " grams", " gramm", " pro gramm", " /g", " eur/g", " euro/g", " g ")) return "gram";
        if (containsAny(l, " kilogram", " kilograms", " kilo", " kg", " /kg")) return "kilogram";
        if (containsAny(l, " ounce", " ounces", " oz", " troy")) return "troy ounce";
        return "";
    }

    private static double gramsPerRequestedUnit(String unit) {
        String u = clean(unit).toLowerCase(Locale.US);
        if (u.equals("gram")) return 31.1034768;
        if (u.equals("kilogram")) return 31.1034768 / 1000.0;
        return 1.0;
    }

    private static String preciousMetalUnitLabel(String unit) {
        String u = clean(unit).toLowerCase(Locale.US);
        if (u.equals("kilogram")) return "kg";
        if (u.equals("gram")) return "g";
        return "troy oz";
    }

    private static String preciousMetalFormula(String baseUnitPrice, double fx, String unit) {
        String u = clean(unit).toLowerCase(Locale.US);
        String fxText = formatFxRate(fx);
        if (u.equals("gram")) return baseUnitPrice + " × " + fxText + " ÷ 31.1034768";
        if (u.equals("kilogram")) return baseUnitPrice + " × " + fxText + " × 1000 ÷ 31.1034768";
        return baseUnitPrice + " × " + fxText;
    }

    private static double parseFlexibleDouble(String value) {
        String s = clean(value).replace(" ", "");
        if (s.isEmpty()) return Double.NaN;
        if (s.contains(",") && s.contains(".")) {
            s = s.replace(",", "");
        } else if (s.contains(",") && !s.contains(".")) {
            s = s.replace(",", ".");
        }
        s = s.replaceAll("[^0-9+\\-.Ee]", "");
        try {
            return Double.parseDouble(s);
        } catch (Exception ignored) {
            return Double.NaN;
        }
    }

    private static String formatConvertedPrice(double v, String currency, String unitLabel) {
        if (Double.isNaN(v)) return "";
        if ("g".equals(unitLabel)) return String.format(Locale.US, "%.2f", v);
        if ("kg".equals(unitLabel)) return String.format(Locale.US, "%,.2f", v);
        return formatPrice(v);
    }

    private static String formatFxRate(double v) {
        if (Double.isNaN(v)) return "";
        if (v >= 10) return String.format(Locale.US, "%.4f", v);
        if (v >= 1) return String.format(Locale.US, "%.5f", v);
        return String.format(Locale.US, "%.6f", v);
    }

    private static boolean shouldReturnStructuredMarketOnly(String query) {
        String l = clean(query).toLowerCase(Locale.US);
        if (containsAny(l, "why", "reason", "analysis", "forecast", "prediction", "news", "compare", "trend")) return false;
        if (looksPreciousMetalPriceQuestion(l) || looksOilPriceQuestion(l)) return true;
        if (containsAny(l, "what is", "how much", "current", "actual", "latest", "live", "today", "now", "price", "rate", "quote", "kurs", "preis")) return true;
        return l.split("\\s+").length <= 6;
    }

    private MarketQuote tryAddEquityQuote(String query, List<SearchItem> items, List<String> debug) {
        List<String[]> candidates = stockQuoteCandidates(query);
        if (candidates.isEmpty()) return null;

        addEquityFinanceSourceItems(candidates, items);

        for (String[] c : candidates) {
            String symbol = c[0];
            String label = c[1];
            try {
                MarketQuote q = fetchYahooQuote(label, symbol);
                if (q != null && !q.price.isEmpty()) {
                    addMarketQuoteItem(q, items);
                    return q;
                }
            } catch (Exception e) {
                debug.add("Yahoo equity quote failed for " + symbol + ": " + e.getClass().getSimpleName() + " " + shorten(e.getMessage(), 70));
            }
        }

        for (String[] c : candidates) {
            String symbol = c[0];
            String label = c[1];
            String stooq = c.length > 2 && !c[2].isEmpty() ? c[2] : symbol.toLowerCase(Locale.US) + ".us";
            try {
                MarketQuote q = fetchStooqCsvQuote(label, stooq);
                if (q != null && !q.price.isEmpty()) {
                    addMarketQuoteItem(q, items);
                    return q;
                }
            } catch (Exception e) {
                debug.add("Stooq equity quote failed for " + stooq + ": " + e.getClass().getSimpleName() + " " + shorten(e.getMessage(), 70));
            }
        }

        debug.add("structured equity quote unavailable; falling back to DDG/finance search snippets");
        return null;
    }

    private void addEquityFinanceSourceItems(List<String[]> candidates, List<SearchItem> items) {
        Set<String> seen = new LinkedHashSet<>();
        for (SearchItem existing : items) {
            if (!existing.url.isEmpty()) seen.add(normalizeKeyUrl(existing.url));
        }
        int addedSymbols = 0;
        for (String[] c : candidates) {
            if (addedSymbols >= 2) break;
            String symbol = clean(c[0]).toUpperCase(Locale.US);
            String label = clean(c[1]);
            if (symbol.isEmpty()) continue;
            addSearchItemIfNew(symbol + ": " + label + " - CNBC quote",
                    "Current stock quote page for " + symbol + ".",
                    "https://www.cnbc.com/quotes/" + symbol,
                    "Finance quote source", items, seen);
            addSearchItemIfNew(label + " | Robinhood",
                    "Stock price, market cap, and quote details for " + symbol + ".",
                    "https://robinhood.com/us/en/stocks/" + symbol + "/",
                    "Finance quote source", items, seen);
            addSearchItemIfNew(symbol + " stock quote - CNN Markets",
                    "Stock quote, financial information, forecast, and company news for " + symbol + ".",
                    "https://www.cnn.com/markets/stocks/" + symbol,
                    "Finance quote source", items, seen);
            addSearchItemIfNew(symbol + " stock quote - Fidelity",
                    "Stock quote summary for " + symbol + ".",
                    "https://digital.fidelity.com/prgw/digital/research/quote/dashboard/summary?symbol=" + symbol,
                    "Finance quote source", items, seen);
            addSearchItemIfNew(symbol + " stock chart - TradingView",
                    "Live market chart and stock quote overview for " + symbol + ".",
                    "https://www.tradingview.com/symbols/NASDAQ-" + symbol + "/",
                    "Finance quote source", items, seen);
            addedSymbols++;
        }
    }

    private List<String[]> stockQuoteCandidates(String query) {
        String lower = clean(query).toLowerCase(Locale.US);
        List<String[]> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        if (!looksEquityQuoteQuestion(lower)) return out;

        addKnownStockCandidates(lower, out, seen);

        Matcher tickerInParentheses = Pattern.compile("(?i)\\(([a-z]{1,5}(?:\\.[a-z]{1,2})?)\\)").matcher(query == null ? "" : query);
        while (tickerInParentheses.find()) addStockCandidate(tickerInParentheses.group(1), tickerInParentheses.group(1).toUpperCase(Locale.US) + " stock price", out, seen);

        Matcher explicitTicker = Pattern.compile("(?i)\\b(?:nasdaq|nyse|amex|ticker|symbol)[:\\s-]+([a-z]{1,6}(?:\\.[a-z]{1,2})?)\\b").matcher(query == null ? "" : query);
        while (explicitTicker.find()) addStockCandidate(explicitTicker.group(1), explicitTicker.group(1).toUpperCase(Locale.US) + " stock price", out, seen);

        Matcher word = Pattern.compile("(?i)\\b[a-z]{1,6}(?:\\.[a-z]{1,2})?\\b").matcher(query == null ? "" : query);
        while (word.find() && out.size() < 8) {
            String token = word.group();
            String t = token.toLowerCase(Locale.US);
            if (isStockQueryStopWord(t)) continue;
            // For queries such as "tsla stock price" or "ibm share price", try the token as a ticker.
            if (t.length() <= 5 || token.contains(".")) addStockCandidate(token, token.toUpperCase(Locale.US) + " stock price", out, seen);
        }
        return out;
    }

    private void addKnownStockCandidates(String lower, List<String[]> out, Set<String> seen) {
        if (containsAny(lower, "tesla", "tsla")) addStockCandidate("TSLA", "Tesla stock price", out, seen);
        if (containsAny(lower, "apple", "aapl")) addStockCandidate("AAPL", "Apple stock price", out, seen);
        if (containsAny(lower, "microsoft", "msft")) addStockCandidate("MSFT", "Microsoft stock price", out, seen);
        if (containsAny(lower, "nvidia", "nvda")) addStockCandidate("NVDA", "NVIDIA stock price", out, seen);
        if (containsAny(lower, "amazon", "amzn")) addStockCandidate("AMZN", "Amazon stock price", out, seen);
        if (containsAny(lower, "alphabet", "google", "googl")) addStockCandidate("GOOGL", "Alphabet stock price", out, seen);
        if (containsAny(lower, "meta", "facebook")) addStockCandidate("META", "Meta stock price", out, seen);
        if (containsAny(lower, "netflix", "nflx")) addStockCandidate("NFLX", "Netflix stock price", out, seen);
        if (containsAny(lower, "amd", "advanced micro devices")) addStockCandidate("AMD", "AMD stock price", out, seen);
        if (containsAny(lower, "intel", "intc")) addStockCandidate("INTC", "Intel stock price", out, seen);
        if (containsAny(lower, "palantir", "pltr")) addStockCandidate("PLTR", "Palantir stock price", out, seen);
        if (containsAny(lower, "broadcom", "avgo")) addStockCandidate("AVGO", "Broadcom stock price", out, seen);
        if (containsAny(lower, "ibm")) addStockCandidate("IBM", "IBM stock price", out, seen);
        if (containsAny(lower, "oracle", "orcl")) addStockCandidate("ORCL", "Oracle stock price", out, seen);
        if (containsAny(lower, "salesforce", "crm")) addStockCandidate("CRM", "Salesforce stock price", out, seen);
        if (containsAny(lower, "berkshire", "brk.b", "brk-b")) addStockCandidate("BRK-B", "Berkshire Hathaway stock price", out, seen);
    }

    private void addStockCandidate(String symbol, String label, List<String[]> out, Set<String> seen) {
        String s = clean(symbol).toUpperCase(Locale.US).replace('.', '-');
        if (s.isEmpty() || !s.matches("[A-Z0-9-]{1,8}")) return;
        if (!seen.add(s)) return;
        out.add(new String[]{s, clean(label), s.toLowerCase(Locale.US) + ".us"});
    }

    private static boolean looksEquityQuoteQuestion(String lower) {
        String l = clean(lower).toLowerCase(Locale.US);
        return containsAny(l, " stock", "stocks", " share", "shares", "equity", "nasdaq", "nyse", "ticker", "quote")
                || (containsAny(l, "price", "market") && l.matches(".*\\b[a-z]{1,6}\\b.*"));
    }

    private static boolean isStockQueryStopWord(String token) {
        String t = token == null ? "" : token.toLowerCase(Locale.US);
        return containsAny(" " + t + " ",
                " stock ", " stocks ", " price ", " quote ", " quotes ", " share ", " shares ", " market ",
                " current ", " latest ", " live ", " today ", " now ", " what ", " is ", " the ", " for ",
                " nasdaq ", " nyse ", " company ", " inc ", " corp ", " corporation ", " value ", " usd ",
                " tesla ", " apple ", " microsoft ", " nvidia ", " amazon ", " alphabet ", " google ",
                " facebook ", " netflix ", " intel ", " palantir ", " broadcom ", " oracle ", " salesforce ");
    }

    private void addMarketQuoteItem(MarketQuote quote, List<SearchItem> items) {
        SearchItem item = new SearchItem(quote.label, quote.evidence(), quote.url, "Structured market quote");
        item.fetchStatus = "direct structured quote - use this before news snippets";
        item.finalUrl = quote.url;
        item.chunks.add(new TextChunk(item, quote.evidence(), 9999));
        items.add(item);
    }

    private MarketQuote fetchYahooQuote(String label, String symbol) throws Exception {
        String enc = URLEncoder.encode(symbol, StandardCharsets.UTF_8.name());
        String url = "https://query1.finance.yahoo.com/v8/finance/chart/" + enc + "?range=1d&interval=1m";
        String text = downloadText(url, "application/json,text/plain,*/*", 260000).text;
        JSONObject root = new JSONObject(text);
        JSONObject chart = root.optJSONObject("chart");
        if (chart == null) throw new IllegalStateException("missing chart object");
        JSONArray result = chart.optJSONArray("result");
        if (result == null || result.length() == 0 || result.isNull(0)) throw new IllegalStateException("empty chart result");
        JSONObject meta = result.getJSONObject(0).optJSONObject("meta");
        if (meta == null) throw new IllegalStateException("missing meta");

        double price = meta.optDouble("regularMarketPrice", Double.NaN);
        if (Double.isNaN(price) || price <= 0) {
            price = meta.optDouble("chartPreviousClose", Double.NaN);
        }
        if (Double.isNaN(price) || price <= 0) throw new IllegalStateException("no numeric market price in Yahoo response");

        String currency = meta.optString("currency", "USD");
        long epoch = meta.optLong("regularMarketTime", 0L);
        String timestamp = epoch > 0 ? formatEpoch(epoch) : "";
        String yahooName = meta.optString("symbol", symbol);
        String exchange = firstNonEmpty(meta.optString("fullExchangeName", ""), meta.optString("exchangeName", ""));
        String marketState = meta.optString("marketState", "");
        String instrumentType = meta.optString("instrumentType", "");
        StringBuilder extra = new StringBuilder();
        if (!yahooName.equals(symbol)) extra.append("Yahoo symbol ").append(yahooName).append(". ");
        if (!exchange.isEmpty()) extra.append("Exchange: ").append(exchange).append(". ");
        if (!marketState.isEmpty()) extra.append("Market state: ").append(marketState).append(". ");
        if (!instrumentType.isEmpty()) extra.append("Instrument type: ").append(instrumentType).append(". ");
        return new MarketQuote(label + " (" + symbol + ")", formatPrice(price), currency, timestamp, "Yahoo Finance chart API", "https://finance.yahoo.com/quote/" + enc, extra.toString());
    }

    private MarketQuote fetchStooqCsvQuote(String label, String symbol) throws Exception {
        String enc = URLEncoder.encode(symbol, StandardCharsets.UTF_8.name());
        String[] urls = new String[]{
                "https://stooq.com/q/l/?s=" + enc + "&f=sd2t2ohlcv&e=csv",
                "https://stooq.com/q/l/?s=" + enc + "&f=sd2t2ohlcv&h&e=csv",
                "https://stooq.pl/q/l/?s=" + enc + "&f=sd2t2ohlcv&e=csv"
        };
        Exception last = null;
        for (String url : urls) {
            try {
                String csv = downloadText(url, "text/csv,text/plain,*/*", 60000).text;
                String[] lines = csv.split("\r?\n");
                if (lines.length < 2) throw new IllegalStateException("CSV has no data line: " + shorten(csv, 100));
                String line = lines[1];
                if (line.toUpperCase(Locale.US).contains("N/D")) throw new IllegalStateException("CSV returned N/D");
                String[] v = splitCsvOrSemicolon(line);
                if (v.length < 7) throw new IllegalStateException("CSV has unexpected columns: " + shorten(line, 100));
                String ts = clean(v[1] + " " + v[2]);
                String extra = "open " + v[3] + ", high " + v[4] + ", low " + v[5];
                return new MarketQuote(label + " (" + symbol + ")", v[6], "USD", ts, "Stooq CSV", url, extra);
            } catch (Exception e) {
                last = e;
            }
        }
        if (last != null) throw last;
        return null;
    }

    private void fetchPagesAndBuildEvidence(String query, List<SearchItem> items, List<String> debug, int maxOpenedLinks, StatusCallback callback) {
        List<String> terms = queryTerms(query);
        int opened = 0;
        for (SearchItem item : items) {
            if (opened >= maxOpenedLinks) break;
            if (!isFetchableUrl(item.url)) continue;
            if (item.source.equals("Structured market quote")) continue;
            if (item.source.equals("Structured weather forecast")) continue;
            if (item.source.equals("Google News RSS")) continue;
            if (!item.chunks.isEmpty() && item.fetchStatus.equals("instant answer")) continue;

            opened++;
            notifyStatus(callback, "Search: opening page " + opened + "/" + maxOpenedLinks + " - " + shorten(item.title, 55));
            try {
                DownloadResult r = downloadText(item.url, "text/html,application/xhtml+xml,application/xml,text/plain,*/*", MAX_DOWNLOAD_CHARS);
                item.finalUrl = r.finalUrl;
                String ct = r.contentType.toLowerCase(Locale.US);
                if (!ct.isEmpty() && !ct.contains("text") && !ct.contains("html") && !ct.contains("xml")) {
                    item.fetchStatus = "opened but skipped non-text content: " + shorten(ct, 40);
                    continue;
                }

                String html = r.text;
                String pageUrl = item.finalUrl.isEmpty() ? item.url : item.finalUrl;
                String title = firstNonEmpty(stripHtml(extractFirst(html, "(?is)<title[^>]*>(.*?)</title>")), item.title);
                String meta = extractMetaDescription(html);
                item.images.addAll(extractImages(html, pageUrl, title, query, terms));

                String readable = extractReadableText(html, title, meta);
                List<String> chunks = chunkText(readable, 620, 140);
                Set<String> seen = new HashSet<>();
                int added = 0;
                for (String c : chunks) {
                    double score = scoreText(c, item.title + " " + item.snippet, terms, query);
                    if (score < 0.25) continue;
                    String key = normalizeTextKey(c);
                    if (!seen.add(key)) continue;
                    item.chunks.add(new TextChunk(item, c, score));
                    added++;
                    if (added >= 8) break;
                }
                String fallback = clean(item.title + ". " + item.snippet + ". " + meta);
                if (fallback.length() > 30) item.chunks.add(new TextChunk(item, fallback, scoreText(fallback, item.title, terms, query) + 0.2));
                item.fetchStatus = "opened, extracted " + item.chunks.size() + " text chunks and " + item.images.size() + " image candidates";
            } catch (Exception e) {
                item.fetchStatus = "could not open: " + e.getClass().getSimpleName();
                debug.add("open failed for " + shorten(item.url, 60) + ": " + e.getClass().getSimpleName());
            }
        }

        for (SearchItem item : items) {
            if (item.source.equals("Google News RSS") && !item.snippet.isEmpty()) {
                double score = scoreText(item.title + ". " + item.snippet, item.title, terms, query) + 0.3;
                item.chunks.add(new TextChunk(item, item.title + ". " + item.snippet, score));
                item.fetchStatus = "RSS snippet evidence";
            }
        }
    }

    private String extractReadableText(String html, String title, String meta) {
        String body = html == null ? "" : html;
        body = body.replaceAll("(?is)<script\\b.*?</script>", " ")
                .replaceAll("(?is)<style\\b.*?</style>", " ")
                .replaceAll("(?is)<noscript\\b.*?</noscript>", " ")
                .replaceAll("(?is)<svg\\b.*?</svg>", " ")
                .replaceAll("(?is)<form\\b.*?</form>", " ")
                .replaceAll("(?is)<header\\b.*?</header>", " ")
                .replaceAll("(?is)<footer\\b.*?</footer>", " ")
                .replaceAll("(?is)<nav\\b.*?</nav>", " ")
                .replaceAll("(?is)<aside\\b.*?</aside>", " ");
        body = body.replaceAll("(?is)</?(p|div|section|article|li|h1|h2|h3|h4|tr|br)[^>]*>", ". ");
        String plain = stripHtml(body);
        plain = removeBoilerplate(plain);
        return clean(title + ". " + meta + ". " + plain);
    }

    private List<ImageSource> extractImages(String html, String pageUrl, String pageTitle, String query, List<String> terms) {
        List<ImageSource> images = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        String meta = extractMetaDescription(html);

        Matcher metaMatcher = Pattern.compile("(?is)<meta\\b([^>]+)>").matcher(html == null ? "" : html);
        while (metaMatcher.find() && images.size() < MAX_TOP_IMAGES) {
            Map<String, String> attrs = parseAttrs(metaMatcher.group(1));
            String key = firstNonEmpty(attrs.get("property"), attrs.get("name")).toLowerCase(Locale.US);
            if (key.equals("og:image") || key.equals("og:image:url") || key.equals("twitter:image") || key.equals("twitter:image:src")) {
                String resolved = resolveUrl(pageUrl, attrs.get("content"));
                if (isUsefulImageUrl(resolved, true) && seen.add(normalizeKeyUrl(resolved))) {
                    String near = clean(pageTitle + ". " + meta);
                    images.add(new ImageSource(resolved, pageUrl, pageTitle, "OpenGraph/Twitter preview image", shorten(near, 320), scoreText(near, pageTitle, terms, query) + 1.1));
                }
            }
        }

        Matcher imgMatcher = Pattern.compile("(?is)<img\\b([^>]+)>").matcher(html == null ? "" : html);
        while (imgMatcher.find() && images.size() < 18) {
            Map<String, String> attrs = parseAttrs(imgMatcher.group(1));
            String src = firstNonEmpty(attrs.get("src"), attrs.get("data-src"), attrs.get("data-original"), attrs.get("data-lazy-src"));
            if (src.isEmpty()) src = firstUrlFromSrcSet(firstNonEmpty(attrs.get("srcset"), attrs.get("data-srcset")));
            String resolved = resolveUrl(pageUrl, src);
            if (!isUsefulImageUrl(resolved, false) || !seen.add(normalizeKeyUrl(resolved))) continue;
            String alt = firstNonEmpty(attrs.get("alt"), attrs.get("title"), attrs.get("aria-label"));
            String nearby = stripHtml(html.substring(Math.max(0, imgMatcher.start() - 450), Math.min(html.length(), imgMatcher.end() + 650)));
            nearby = removeBoilerplate(nearby);
            double score = scoreText(alt + ". " + nearby, pageTitle, terms, query);
            if (score < 0.35 && alt.length() < 8) continue;
            images.add(new ImageSource(resolved, pageUrl, pageTitle, alt, shorten(nearby, 360), score));
        }

        Collections.sort(images, new Comparator<ImageSource>() {
            public int compare(ImageSource a, ImageSource b) { return Double.compare(b.score, a.score); }
        });
        if (images.size() > MAX_TOP_IMAGES) return new ArrayList<>(images.subList(0, MAX_TOP_IMAGES));
        return images;
    }

    private List<TextChunk> rankChunks(List<SearchItem> items, int maxChunks) {
        List<TextChunk> all = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (SearchItem item : items) {
            for (TextChunk c : item.chunks) {
                if (c.text.length() < 35) continue;
                if (seen.add(normalizeTextKey(c.text))) all.add(c);
            }
        }
        Collections.sort(all, new Comparator<TextChunk>() {
            public int compare(TextChunk a, TextChunk b) { return Double.compare(b.score, a.score); }
        });
        if (all.size() > maxChunks) return new ArrayList<>(all.subList(0, maxChunks));
        return all;
    }

    private List<ImageSource> rankImages(List<SearchItem> items, int maxImages) {
        List<ImageSource> all = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (SearchItem item : items) {
            for (ImageSource img : item.images) {
                if (seen.add(normalizeKeyUrl(img.imageUrl))) all.add(img);
            }
        }
        Collections.sort(all, new Comparator<ImageSource>() {
            public int compare(ImageSource a, ImageSource b) { return Double.compare(b.score, a.score); }
        });
        if (all.size() > maxImages) return new ArrayList<>(all.subList(0, maxImages));
        return all;
    }

    private List<SearchItem> rankSearchItems(List<SearchItem> items, String query) {
        List<String> terms = queryTerms(query);
        List<SearchItem> ranked = new ArrayList<>(items);
        Collections.sort(ranked, new Comparator<SearchItem>() {
            public int compare(SearchItem a, SearchItem b) {
                return Double.compare(candidateScore(b, terms, query), candidateScore(a, terms, query));
            }
        });
        return ranked;
    }

    private double candidateScore(SearchItem item, List<String> terms, String query) {
        String text = clean(item.title + " " + item.snippet);
        double score = scoreText(text, item.title, terms, query);
        if (item.source.contains("Structured")) score += 1000;
        if (item.source.contains("Instant")) score += 4;
        if (item.source.contains("DuckDuckGo HTML")) score += 1.2;
        if (item.source.contains("DuckDuckGo Lite")) score += 0.8;
        if (item.source.contains("Google News")) score += looksCurrentQuestion(query) ? 1.0 : -0.4;
        if (looksEquityQuoteQuestion(query.toLowerCase(Locale.US)) && isFinanceQuoteSource(item)) score += 2.8;
        if (!item.snippet.isEmpty()) score += 0.3;
        return score;
    }

    private static boolean isFinanceQuoteSource(SearchItem item) {
        String text = clean(item.title + " " + item.url).toLowerCase(Locale.US);
        return containsAny(text,
                "cnbc.com/quotes", "finance.yahoo.com/quote", "robinhood.com", "fidelity.com", "cnn.com/markets/stocks",
                "marketwatch.com", "nasdaq.com/market-activity/stocks", "tradingview.com/symbols", "investing.com/equities",
                "finanzen.net/aktien", "hl.co.uk/shares");
    }

    private void addSnippetFallbackChunks(String query, List<SearchItem> items, List<TextChunk> out, int maxChunks) {
        List<String> terms = queryTerms(query);
        for (SearchItem item : items) {
            String evidence = clean(item.title + ". " + item.snippet);
            if (evidence.length() < 30) continue;
            out.add(new TextChunk(item, evidence, scoreText(evidence, item.title, terms, query)));
            if (out.size() >= maxChunks) break;
        }
    }

    private String buildPromptContext(String query, List<TextChunk> chunks, List<ImageSource> images, List<String> debug, String directAnswer) {
        StringBuilder p = new StringBuilder();
        p.append("WEB RAG CONTEXT\nQuery: ").append(shorten(query, 180)).append("\n");
        if (!clean(directAnswer).isEmpty()) {
            p.append("DETERMINISTIC STRUCTURED ANSWER: ").append(shorten(directAnswer, 420)).append("\n");
            p.append("For live price/rate/weather/currency/calculation questions, use this structured answer first and cite [S1]. Do not replace it with news or generic web snippets.\n");
        }
        p.append("Instructions:\n");
        p.append("- Answer only from the evidence. Cite text as [S1], [S2].\n");
        p.append("- Image evidence [I1] contains image URL + alt/caption/nearby text. Do not say you visually inspected it unless your multimodal model receives the image pixels.\n");
        p.append("- If evidence is weak, blocked, or only from snippets/RSS, say so.\n\n");
        int i = 1;
        for (TextChunk c : chunks) {
            String url = c.item.finalUrl.isEmpty() ? c.item.url : c.item.finalUrl;
            String block = "[S" + i + "] " + shorten(c.item.title.isEmpty() ? "Untitled source" : c.item.title, 100) +
                    " | " + shorten(c.item.source, 30) + " | " + shorten(url, 150) + "\n" +
                    "Evidence: " + shorten(c.text, MAX_SOURCE_CHARS) + "\n\n";
            if (p.length() + block.length() > MAX_PROMPT_CONTEXT_CHARS) break;
            p.append(block);
            i++;
        }
        int j = 1;
        for (ImageSource img : images) {
            String block = "[I" + j + "] " + shorten(img.pageTitle.isEmpty() ? "Image evidence" : img.pageTitle, 95) +
                    " | " + shorten(img.pageUrl, 140) + "\n" +
                    "Image URL: " + shorten(img.imageUrl, 170) + "\n" +
                    "Alt/caption/nearby: " + shorten(clean(img.altText + ". " + img.captionOrNearbyText), 420) + "\n\n";
            if (p.length() + block.length() > MAX_PROMPT_CONTEXT_CHARS) break;
            p.append(block);
            j++;
        }
        if (!debug.isEmpty() && p.length() < MAX_PROMPT_CONTEXT_CHARS - 250) {
            p.append("Retrieval notes: ").append(shorten(join(debug, "; "), 230));
        }
        return p.toString().trim();
    }

    private String buildDisplayText(List<TextChunk> chunks, List<ImageSource> images, List<String> debug, String directAnswer, SearchOptions options) {
        StringBuilder d = new StringBuilder("Agentic RAG: plan → structured tools → search fallback → open pages → extract text/images → chunk → rank.\n");
        d.append("Search settings: max results ").append(options.maxResults).append(", ").append(options.describeTimeLimit()).append(".\n");
        String planLine = extractToolPlanDebug(debug);
        if (!planLine.isEmpty()) d.append("Tool plan: ").append(planLine).append("\n");
        d.append("\n");
        if (!clean(directAnswer).isEmpty()) {
            d.append("DIRECT ANSWER: ").append(directAnswer).append("\n\n");
        }
        int i = 1;
        for (TextChunk c : chunks) {
            String url = c.item.finalUrl.isEmpty() ? c.item.url : c.item.finalUrl;
            String label = c.item.title.isEmpty() ? "Untitled source" : c.item.title;
            d.append("S").append(i).append(". ");
            if (!url.isEmpty()) {
                d.append("[").append(escapeMarkdownLinkText(label)).append("](").append(url).append(")");
            } else {
                d.append(label);
            }
            d.append("\n");
            d.append("   ").append(c.item.source).append(" · ").append(c.item.fetchStatus).append(" · score ").append(String.format(Locale.US, "%.2f", c.score)).append("\n");
            d.append("   ").append(shorten(c.text, 230)).append("\n");
            i++;
        }
        int j = 1;
        for (ImageSource img : images) {
            String pageLabel = img.pageTitle.isEmpty() ? "source page" : img.pageTitle;
            d.append("\nI").append(j).append(". Image evidence from ");
            if (!img.pageUrl.isEmpty()) {
                d.append("[").append(escapeMarkdownLinkText(pageLabel)).append("](").append(img.pageUrl).append(")");
            } else {
                d.append(pageLabel);
            }
            d.append("\n");
            d.append("   score ").append(String.format(Locale.US, "%.2f", img.score)).append(" · ").append(shorten(clean(img.altText + ". " + img.captionOrNearbyText), 210)).append("\n");
            j++;
        }
        if (!debug.isEmpty()) d.append("\nNotes: ").append(shorten(join(debug, "; "), 500));
        return d.toString().trim();
    }


    private static String extractToolPlanDebug(List<String> debug) {
        if (debug == null) return "";
        for (String line : debug) {
            String cleaned = clean(line);
            if (cleaned.toLowerCase(Locale.US).startsWith("tool plan:")) {
                return clean(cleaned.substring("tool plan:".length()));
            }
        }
        return "";
    }

    private double scoreText(String text, String hint, List<String> terms, String fullQuery) {
        String h = clean(text).toLowerCase(Locale.US);
        String hi = clean(hint).toLowerCase(Locale.US);
        if (h.isEmpty()) return 0;
        double score = 0;
        String q = clean(fullQuery).toLowerCase(Locale.US);
        if (!q.isEmpty() && h.contains(q)) score += 4.0;
        for (String t : terms) {
            int c = countOccurrences(h, t);
            if (c > 0) score += Math.min(3, c);
            if (hi.contains(t)) score += 0.6;
        }
        if (h.matches(".*\\b(19|20)[0-9]{2}\\b.*")) score += 0.25;
        if (h.matches(".*\\b[0-9]+([.,][0-9]+)?\\b.*")) score += 0.15;
        if (h.length() > 170 && h.length() < 900) score += 0.2;
        return score;
    }

    private List<String> chunkText(String text, int targetChars, int overlapChars) {
        String cleaned = clean(text);
        List<String> chunks = new ArrayList<>();
        if (cleaned.isEmpty()) return chunks;
        String[] sentences = cleaned.split("(?<=[.!?])\\s+|\\s{3,}");
        StringBuilder cur = new StringBuilder();
        for (String s0 : sentences) {
            String s = clean(s0);
            if (s.length() < 24) continue;
            if (s.length() > 900) s = s.substring(0, 900);
            if (cur.length() + s.length() + 1 > targetChars && cur.length() > 0) {
                chunks.add(cur.toString().trim());
                String tail = cur.substring(Math.max(0, cur.length() - overlapChars));
                cur.setLength(0);
                cur.append(tail).append(' ');
            }
            cur.append(s).append(' ');
        }
        if (cur.length() > 40) chunks.add(cur.toString().trim());
        if (chunks.isEmpty() && cleaned.length() > 40) chunks.add(cleaned.substring(0, Math.min(cleaned.length(), targetChars)));
        return chunks;
    }

    private List<String> queryTerms(String query) {
        Set<String> stop = new LinkedHashSet<>();
        String[] sw = {"what","when","where","which","with","from","that","this","there","their","latest","current","find","give","show","about","into","using","answer","please","tell","news","today","now","does","have","will","would","could","should","best","good","make","more","less","than","then","also"};
        Collections.addAll(stop, sw);
        List<String> terms = new ArrayList<>();
        String normalized = query.toLowerCase(Locale.US).replaceAll("[^a-z0-9]+", " ");
        for (String t : normalized.split("\\s+")) {
            if (t.length() >= 3 && !stop.contains(t) && !terms.contains(t)) terms.add(t);
        }
        return terms;
    }

    private void notifyStatus(StatusCallback callback, String status) {
        if (callback != null && status != null && !status.trim().isEmpty()) {
            callback.onStatus(status.trim());
        }
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static String normalizeTimelimit(String value) {
        String t = value == null ? "" : value.trim().toLowerCase(Locale.US);
        if (t.equals("d") || t.equals("w") || t.equals("m") || t.equals("y")) return t;
        return "";
    }

    private String duckDuckGoTimeParam(SearchOptions options) throws Exception {
        if (options == null || !options.hasTimeLimit()) return "";
        return "&df=" + URLEncoder.encode(options.timelimit, StandardCharsets.UTF_8.name());
    }

    private String googleNewsQuery(String query, SearchOptions options) {
        String q = clean(query);
        if (options != null && options.timelimit.equals("d")) return q + " when:1d";
        if (options != null && options.timelimit.equals("w")) return q + " when:7d";
        if (options != null && options.timelimit.equals("m")) return q + " when:31d";
        if (options != null && options.timelimit.equals("y")) return q + " when:365d";
        return looksCurrentQuestion(q) ? q + " when:7d" : q;
    }

    private DownloadResult downloadText(String urlText, String accept, int maxChars) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(urlText).openConnection();
        c.setInstanceFollowRedirects(true);
        c.setRequestMethod("GET");
        c.setConnectTimeout(15000);
        c.setReadTimeout(20000);
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/125 Mobile Safari/537.36 WebRAGBot/2.0");
        c.setRequestProperty("Accept", accept);
        c.setRequestProperty("Accept-Language", "en-US,en;q=0.9");
        c.setRequestProperty("Connection", "close");
        int code = c.getResponseCode();
        InputStream stream = code >= 200 && code < 300 ? c.getInputStream() : c.getErrorStream();
        if (stream == null) throw new IllegalStateException("HTTP " + code + " with empty response");
        String contentType = c.getContentType() == null ? "" : c.getContentType();
        Charset charset = charsetFromContentType(contentType);
        BufferedReader r = new BufferedReader(new InputStreamReader(stream, charset));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = r.readLine()) != null) {
            sb.append(line).append('\n');
            if (sb.length() >= maxChars) break;
        }
        r.close();
        String finalUrl = c.getURL() == null ? urlText : c.getURL().toString();
        c.disconnect();
        if (code < 200 || code >= 300) throw new IllegalStateException("HTTP " + code + ": " + shorten(sb.toString(), 120));
        return new DownloadResult(sb.toString(), finalUrl, contentType);
    }

    private DownloadResult downloadPostText(String urlText, String payload, String accept, int maxChars) throws Exception {
        byte[] body = payload == null ? new byte[0] : payload.getBytes(StandardCharsets.UTF_8);
        HttpURLConnection c = (HttpURLConnection) new URL(urlText).openConnection();
        c.setInstanceFollowRedirects(true);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(15000);
        c.setReadTimeout(20000);
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/125 Mobile Safari/537.36 WebRAGBot/2.1");
        c.setRequestProperty("Accept", accept);
        c.setRequestProperty("Accept-Language", "en-US,en;q=0.9");
        c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
        c.setRequestProperty("Content-Length", String.valueOf(body.length));
        c.setRequestProperty("Connection", "close");
        try (java.io.OutputStream outputStream = c.getOutputStream()) {
            outputStream.write(body);
        }
        int code = c.getResponseCode();
        InputStream stream = code >= 200 && code < 300 ? c.getInputStream() : c.getErrorStream();
        if (stream == null) throw new IllegalStateException("HTTP " + code + " with empty response");
        String contentType = c.getContentType() == null ? "" : c.getContentType();
        Charset charset = charsetFromContentType(contentType);
        BufferedReader r = new BufferedReader(new InputStreamReader(stream, charset));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = r.readLine()) != null) {
            sb.append(line).append('\n');
            if (sb.length() >= maxChars) break;
        }
        r.close();
        String finalUrl = c.getURL() == null ? urlText : c.getURL().toString();
        c.disconnect();
        if (code < 200 || code >= 300) throw new IllegalStateException("HTTP " + code + ": " + shorten(sb.toString(), 120));
        return new DownloadResult(sb.toString(), finalUrl, contentType);
    }

    private static Charset charsetFromContentType(String contentType) {
        Matcher m = Pattern.compile("(?i)charset=([a-z0-9_\\-]+)").matcher(contentType == null ? "" : contentType);
        if (m.find()) {
            try { return Charset.forName(m.group(1)); } catch (Exception ignored) { }
        }
        return StandardCharsets.UTF_8;
    }

    private static String extractMetaDescription(String html) {
        Matcher m = Pattern.compile("(?is)<meta\\b([^>]+)>").matcher(html == null ? "" : html);
        while (m.find()) {
            Map<String, String> attrs = parseAttrs(m.group(1));
            String key = firstNonEmpty(attrs.get("name"), attrs.get("property")).toLowerCase(Locale.US);
            if (key.equals("description") || key.equals("og:description") || key.equals("twitter:description")) return stripHtml(attrs.get("content"));
        }
        return "";
    }

    private static Map<String, String> parseAttrs(String text) {
        Map<String, String> attrs = new LinkedHashMap<>();
        if (text == null) return attrs;
        Matcher q = Pattern.compile("([a-zA-Z_:][-a-zA-Z0-9_:.]*)\\s*=\\s*([\"'])(.*?)\\2").matcher(text);
        while (q.find()) attrs.put(q.group(1).toLowerCase(Locale.US), decodeHtml(q.group(3)));
        Matcher u = Pattern.compile("([a-zA-Z_:][-a-zA-Z0-9_:.]*)\\s*=\\s*([^\\s\"'>]+)").matcher(text);
        while (u.find()) if (!attrs.containsKey(u.group(1).toLowerCase(Locale.US))) attrs.put(u.group(1).toLowerCase(Locale.US), decodeHtml(u.group(2)));
        return attrs;
    }

    private static String firstUrlFromSrcSet(String srcset) {
        if (srcset == null) return "";
        for (String part : srcset.split(",")) {
            String[] bits = clean(part).split("\\s+");
            if (bits.length > 0 && !bits[0].isEmpty()) return bits[0];
        }
        return "";
    }

    private static String resolveUrl(String pageUrl, String src) {
        String s = clean(src);
        if (s.isEmpty() || s.startsWith("data:")) return "";
        try {
            if (s.startsWith("//")) return "https:" + s;
            return new URL(new URL(pageUrl), s).toString();
        } catch (Exception e) {
            return s;
        }
    }

    private static boolean isUsefulImageUrl(String url, boolean allowPreviewNoExt) {
        if (!isFetchableUrl(url)) return false;
        String l = url.toLowerCase(Locale.US);
        if (containsAny(l, "sprite", "favicon", "spacer", "blank.gif")) return false;
        if (containsAny(l, "logo", "icon")) return false;
        if (l.endsWith(".svg") || l.endsWith(".gif")) return false;
        if (allowPreviewNoExt) return true;
        return containsAny(l, ".jpg", ".jpeg", ".png", ".webp", ".avif", "image");
    }

    private static List<SearchItem> dedupe(List<SearchItem> items, int max) {
        List<SearchItem> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (SearchItem item : items) {
            if (item.title.isEmpty() && item.snippet.isEmpty() && item.url.isEmpty()) continue;
            String key = !item.url.isEmpty() ? normalizeKeyUrl(item.url) : item.title.toLowerCase(Locale.US);
            if (seen.add(key)) out.add(item);
            if (out.size() >= max) break;
        }
        return out;
    }

    private static int countLinks(List<SearchItem> items) {
        int n = 0;
        for (SearchItem i : items) if (isFetchableUrl(i.url)) n++;
        return n;
    }

    private static boolean looksCurrentQuestion(String q) {
        String l = q.toLowerCase(Locale.US);
        return containsAny(l, "latest", "today", "now", "current", "news", "price", "stock", "weather", "score", "2026", "2027", "breaking");
    }

    private static String normalizeDuckDuckGoUrl(String href) {
        String v = decodeHtml(clean(href));
        try {
            int idx = v.indexOf("uddg=");
            if (idx >= 0) {
                String encoded = v.substring(idx + 5);
                int amp = encoded.indexOf('&');
                if (amp >= 0) encoded = encoded.substring(0, amp);
                return URLDecoder.decode(encoded, StandardCharsets.UTF_8.name());
            }
            if (v.startsWith("//")) return "https:" + v;
            if (v.startsWith("/")) return "https://duckduckgo.com" + v;
            return v;
        } catch (Exception e) {
            return v;
        }
    }

    private static String normalizeKeyUrl(String url) {
        String k = clean(url).toLowerCase(Locale.US);
        int hash = k.indexOf('#');
        if (hash >= 0) k = k.substring(0, hash);
        while (k.endsWith("/")) k = k.substring(0, k.length() - 1);
        return k;
    }

    private static String normalizeTextKey(String text) {
        String k = clean(text).toLowerCase(Locale.US).replaceAll("[^a-z0-9]+", " ").trim();
        return k.length() > 220 ? k.substring(0, 220) : k;
    }

    private static boolean isFetchableUrl(String url) {
        String l = clean(url).toLowerCase(Locale.US);
        return l.startsWith("http://") || l.startsWith("https://");
    }

    private static String stripHtml(String value) {
        if (value == null) return "";
        String v = value.replaceAll("(?is)<script\\b.*?</script>", " ")
                .replaceAll("(?is)<style\\b.*?</style>", " ")
                .replaceAll("(?is)<!--.*?-->", " ")
                .replaceAll("(?is)<[^>]+>", " ");
        return clean(decodeHtml(v));
    }

    private static String removeBoilerplate(String value) {
        return clean(value).replaceAll("(?i)\\b(accept all cookies|cookie settings|privacy policy|terms of use|subscribe to our newsletter|enable javascript|sign in|log in)\\b", " ").trim();
    }

    private static String decodeHtml(String value) {
        if (value == null) return "";
        String out = value.replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'")
                .replace("&apos;", "'").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&nbsp;", " ").replace("&ndash;", "–").replace("&mdash;", "—");
        Matcher dec = Pattern.compile("&#(\\d+);").matcher(out);
        StringBuffer sb = new StringBuffer();
        while (dec.find()) {
            try { dec.appendReplacement(sb, Matcher.quoteReplacement(new String(Character.toChars(Integer.parseInt(dec.group(1)))))); }
            catch (Exception e) { dec.appendReplacement(sb, Matcher.quoteReplacement(dec.group(0))); }
        }
        dec.appendTail(sb);
        Matcher hex = Pattern.compile("&#x([0-9a-fA-F]+);").matcher(sb.toString());
        StringBuffer sb2 = new StringBuffer();
        while (hex.find()) {
            try { hex.appendReplacement(sb2, Matcher.quoteReplacement(new String(Character.toChars(Integer.parseInt(hex.group(1), 16))))); }
            catch (Exception e) { hex.appendReplacement(sb2, Matcher.quoteReplacement(hex.group(0))); }
        }
        hex.appendTail(sb2);
        return sb2.toString();
    }

    private static String firstNonEmpty(String... vals) {
        if (vals == null) return "";
        for (String v : vals) if (v != null && !v.trim().isEmpty()) return v.trim();
        return "";
    }

    private static boolean containsAny(String v, String... needles) {
        if (v == null) return false;
        for (String n : needles) if (v.contains(n)) return true;
        return false;
    }

    private static int countOccurrences(String text, String term) {
        int n = 0, idx = 0;
        while ((idx = text.indexOf(term, idx)) >= 0) { n++; idx += term.length(); }
        return n;
    }

    private static String titleFromText(String text) {
        String c = clean(text);
        int dash = c.indexOf(" - ");
        return shorten(dash > 0 ? c.substring(0, dash) : c, 90);
    }

    private static String extractFirst(String text, String regex) {
        Matcher m = Pattern.compile(regex).matcher(text == null ? "" : text);
        return m.find() ? m.group(1) : "";
    }

    private static String xmlTag(String block, String tag) {
        return stripHtml(extractFirst(block, "(?is)<" + tag + ">(.*?)</" + tag + ">"));
    }

    private static boolean looksLikeNavigation(String text) {
        String l = clean(text).toLowerCase(Locale.US);
        return l.equals("next") || l.equals("previous") || l.equals("more") || l.contains("duckduckgo");
    }

    private static String formatEpoch(long epochSeconds) {
        try {
            SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss 'UTC'", Locale.US);
            fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
            return fmt.format(new Date(epochSeconds * 1000L));
        } catch (Exception e) {
            return String.valueOf(epochSeconds);
        }
    }

    private static String formatPrice(double v) {
        if (Math.abs(v) >= 1000) return String.format(Locale.US, "%,.2f", v);
        if (Math.abs(v) >= 10) return String.format(Locale.US, "%.2f", v);
        return String.format(Locale.US, "%.5f", v);
    }

    private static String formatAmount(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return "";
        String formatted;
        double av = Math.abs(v);
        if (av >= 1000) formatted = String.format(Locale.US, "%,.2f", v);
        else if (av >= 1) formatted = String.format(Locale.US, "%.2f", v);
        else formatted = String.format(Locale.US, "%.6f", v);
        return formatted.replaceAll("(\\.[0-9]*?)0+$", "$1").replaceAll("\\.$", "");
    }

    private static String[] splitCsvOrSemicolon(String line) {
        if (line == null) return new String[0];
        return line.indexOf(';') >= 0 ? line.split(";") : line.split(",");
    }

    private static boolean looksStaleNewsTitle(String title) {
        String t = clean(title).toLowerCase(Locale.US);
        if (t.matches(".*\\b20(1[0-9]|2[0-5])\\b.*")) return true;
        return t.contains("prediction") || t.contains("forecast") || t.contains("key levels") || t.contains("limited upside");
    }

    private static String escapeMarkdownLinkText(String text) {
        return clean(text).replace("[", "(").replace("]", ")").replace("\n", " ");
    }

    private static String removeUrls(String text) {
        if (text == null) return "";
        return clean(text.replaceAll("https?://\\S+", " ").replaceAll("www\\.\\S+", " "));
    }

    private static String clean(String v) {
        if (v == null) return "";
        return v.replace('\u00A0', ' ').replaceAll("\\s+", " ").trim();
    }

    private static String shorten(String v, int max) {
        String c = clean(v);
        if (max <= 1 || c.length() <= max) return c;
        return c.substring(0, max - 1) + "…";
    }

    private static String join(List<String> values, String sep) {
        StringBuilder b = new StringBuilder();
        for (String v : values) {
            if (b.length() > 0) b.append(sep);
            b.append(v);
        }
        return b.toString();
    }
}
