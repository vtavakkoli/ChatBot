package ai.chatbot.litert;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.graphics.Typeface;
import android.text.SpannableString;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.method.LinkMovementMethod;
import android.text.style.BackgroundColorSpan;
import android.text.style.ClickableSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.EdgeToEdge;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class ChatActivity extends AppCompatActivity {
    private static final int MAX_LOCAL_PROMPT_CHARS = 3200;
    private static final int MAX_SEARCH_CONTEXT_CHARS = 2000;
    private static final int MAX_RETRY_CONTEXT_CHARS = 900;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final LiteRtGemmaClient llmClient = new LiteRtGemmaClient();
    private final InternetSearchClient searchClient = new InternetSearchClient();

    private TextView modelStatusText;
    private LinearLayout messageContainer;
    private EditText questionInput;
    private Button settingsButton;
    private Button sendButton;
    private ProgressBar progressBar;
    private ScrollView chatScrollView;

    private final List<ModelInfo> localModels = new ArrayList<>();
    private String loadedModelPath = "";
    private boolean loadedUseGpu = false;
    private boolean modelLoadInProgress = false;

    private static class BotOutput {
        final String answer;
        final InternetSearchClient.SearchResult searchResult;
        final String runStats;

        BotOutput(String answer, InternetSearchClient.SearchResult searchResult) {
            this(answer, searchResult, "");
        }

        BotOutput(String answer, InternetSearchClient.SearchResult searchResult, String runStats) {
            this.answer = answer;
            this.searchResult = searchResult;
            this.runStats = runStats == null ? "" : runStats;
        }
    }

    private static class ChatParts {
        final String thinking;
        final String answer;

        ChatParts(String thinking, String answer) {
            this.thinking = thinking;
            this.answer = answer;
        }
    }

    private static class MessageSegment {
        final boolean code;
        final String language;
        final String text;

        MessageSegment(boolean code, String language, String text) {
            this.code = code;
            this.language = language == null ? "" : language.trim();
            this.text = text == null ? "" : text;
        }
    }

    private static class SpanResult {
        final SpannableString text;
        final boolean hasLinks;

        SpanResult(SpannableString text, boolean hasLinks) {
            this.text = text;
            this.hasLinks = hasLinks;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        EdgeToEdge.enable(this);
        setContentView(R.layout.activity_chat);

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.chatRoot), (view, insets) -> {
            Insets systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            view.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom);
            return insets;
        });

        modelStatusText = findViewById(R.id.modelStatusText);
        messageContainer = findViewById(R.id.messageContainer);
        questionInput = findViewById(R.id.questionInput);
        settingsButton = findViewById(R.id.settingsButton);
        sendButton = findViewById(R.id.sendButton);
        progressBar = findViewById(R.id.progressBar);
        chatScrollView = findViewById(R.id.chatScrollView);

        settingsButton.setOnClickListener(view -> startActivity(new Intent(this, SettingsActivity.class)));
        sendButton.setOnClickListener(view -> askQuestion());

        questionInput.setOnEditorActionListener((textView, actionId, keyEvent) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                askQuestion();
                return true;
            }
            return false;
        });

        addBotMessage("Welcome. I will load your selected local model automatically when this chat opens. Use Settings to choose the model, GPU, internet search, recency, maximum results, and formatting options.", null);
        loadLocalModelList(true);
    }

    @Override
    protected void onDestroy() {
        llmClient.close();
        executor.shutdownNow();
        super.onDestroy();
    }

    private void loadLocalModelList(boolean autoLoad) {
        localModels.clear();
        localModels.addAll(LocalModelStore.listLocalModels(this));

        if (localModels.isEmpty()) {
            loadedModelPath = "";
            modelStatusText.setText("No local .litertlm model found. Open Model Repository and download a model first.");
            setLoading(false);
            sendButton.setEnabled(false);
            return;
        }

        if (autoLoad) {
            loadConfiguredModelIfNeeded();
        } else if (loadedModelPath == null || loadedModelPath.isEmpty()) {
            modelStatusText.setText("Local model found. Open chat again or tap Settings to choose the model.");
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (modelStatusText != null) {
            loadLocalModelList(true);
        }
    }

    private ModelInfo configuredOrFirstModel() {
        if (localModels.isEmpty()) return null;
        String savedPath = ChatSettings.getLastModelPath(this);
        if (savedPath != null && !savedPath.trim().isEmpty()) {
            for (ModelInfo model : localModels) {
                if (savedPath.equals(model.localPath) && model.localPath != null && new File(model.localPath).exists()) {
                    return model;
                }
            }
        }
        return localModels.get(0);
    }

    private void loadConfiguredModelIfNeeded() {
        if (modelLoadInProgress) return;

        ModelInfo model = configuredOrFirstModel();
        if (model == null || model.localPath == null) {
            loadedModelPath = "";
            modelStatusText.setText("No local model selected.");
            setLoading(false);
            return;
        }

        File file = new File(model.localPath);
        if (!file.exists()) {
            loadedModelPath = "";
            modelStatusText.setText("Saved model was not found. Open Settings and choose another model.");
            setLoading(false);
            return;
        }

        boolean useGpu = ChatSettings.isGpuEnabled(this);
        if (model.localPath.equals(loadedModelPath) && loadedUseGpu == useGpu) {
            modelStatusText.setText("Ready: " + model.fileName + settingsSummary());
            setLoading(false);
            return;
        }

        modelLoadInProgress = true;
        setLoading(true);
        modelStatusText.setText("Loading local model: " + model.fileName + (useGpu ? " with GPU" : " with CPU"));

        executor.execute(() -> {
            String message;
            boolean success = false;
            try {
                llmClient.load(getApplicationContext(), model.localPath, useGpu);
                loadedModelPath = model.localPath;
                loadedUseGpu = useGpu;
                ChatSettings.setLastModelPath(getApplicationContext(), loadedModelPath);
                message = "Ready: " + model.fileName + settingsSummary();
                success = true;
            } catch (Exception error) {
                loadedModelPath = "";
                message = "Could not load model: " + safeMessage(error) + "\nOpen Settings to choose another model or disable GPU.";
            }
            boolean finalSuccess = success;
            String finalMessage = message;
            mainHandler.post(() -> {
                modelLoadInProgress = false;
                modelStatusText.setText(finalMessage);
                setLoading(false);
                sendButton.setEnabled(finalSuccess);
            });
        });
    }

    private void askQuestion() {
        String question = questionInput.getText().toString().trim();
        if (question.isEmpty()) {
            questionInput.setError("Please write a question");
            return;
        }

        ModelInfo selected = configuredOrFirstModel();
        if (selected == null || selected.localPath == null || !new File(selected.localPath).exists()) {
            addBotMessage("No local model is available. Open Model Repository and download one first.", null);
            return;
        }

        if (modelLoadInProgress || loadedModelPath == null || loadedModelPath.isEmpty()) {
            addBotMessage("The local model is still loading. Please send your question after the status shows Ready.", null);
            loadConfiguredModelIfNeeded();
            return;
        }

        String modelPath = selected.localPath;
        boolean useGpu = ChatSettings.isGpuEnabled(this);
        if (!modelPath.equals(loadedModelPath) || loadedUseGpu != useGpu) {
            addBotMessage("Settings changed. I am loading the selected model now. Send the question again when the status shows Ready.", null);
            loadConfiguredModelIfNeeded();
            return;
        }

        boolean useSearch = ChatSettings.isSearchEnabled(this);
        InternetSearchClient.SearchOptions baseSearchOptions = new InternetSearchClient.SearchOptions(
                ChatSettings.getMaxResults(this),
                ChatSettings.getRecentCode(this),
                ChatSettings.getDefaultWeatherLocation(this)
        );
        questionInput.setText("");
        addUserMessage(question);
        setLoading(true);

        executor.execute(() -> {
            BotOutput output;
            long searchMs = 0L;
            long plannerMs = 0L;
            LiteRtGemmaClient.GenerationResult plannerGeneration = null;
            InternetSearchClient.SearchOptions effectiveSearchOptions = baseSearchOptions;
            try {
                InternetSearchClient.SearchResult searchResult;
                if (useSearch) {
                    try {
                        postStatus("Agent: planning which tool to use...");
                        long plannerStarted = System.nanoTime();
                        plannerGeneration = llmClient.generateWithStats(
                                getApplicationContext(),
                                modelPath,
                                buildAgentPlannerPrompt(question),
                                useGpu
                        );
                        plannerMs = Math.max(1L, (System.nanoTime() - plannerStarted) / 1_000_000L);
                        String agentPlanHint = cleanAgentPlan(plannerGeneration.text);
                        effectiveSearchOptions = new InternetSearchClient.SearchOptions(
                                baseSearchOptions.maxResults,
                                baseSearchOptions.timelimit,
                                baseSearchOptions.defaultWeatherLocation,
                                agentPlanHint
                        );
                    } catch (Exception plannerError) {
                        postStatus("Agent planner unavailable; using deterministic planner...");
                        effectiveSearchOptions = baseSearchOptions;
                    }

                    long searchStarted = System.nanoTime();
                    InternetSearchClient.SearchOptions finalSearchOptions = effectiveSearchOptions;
                    searchResult = searchClient.search(
                            question,
                            finalSearchOptions,
                            status -> postStatus(status)
                    );
                    searchMs = Math.max(1L, (System.nanoTime() - searchStarted) / 1_000_000L);
                } else {
                    postStatus("Internet search disabled. Generating local answer...");
                    searchResult = new InternetSearchClient.SearchResult("Internet search disabled by user.", "Internet search disabled.", false);
                }

                if (useSearch && searchResult != null && searchResult.directAnswer != null && !searchResult.directAnswer.trim().isEmpty()) {
                    postStatus("Structured live data found. Returning deterministic answer...");
                    String runStats = buildRunStats(useSearch, effectiveSearchOptions, searchMs, null, false, plannerGeneration, plannerMs)
                            + "\nGeneration: skipped because structured live data was available.";
                    output = new BotOutput(searchResult.directAnswer.trim(), searchResult, runStats);
                } else {
                    postStatus("Building local model prompt...");
                    String prompt = buildPrompt(question, searchResult, useSearch);
                    LiteRtGemmaClient.GenerationResult generation;
                    boolean retriedWithCompressedPrompt = false;
                    try {
                        postStatus("Generating answer locally...");
                        generation = llmClient.generateWithStats(getApplicationContext(), modelPath, prompt, useGpu);
                    } catch (Exception firstError) {
                        if (isInputTooLongError(firstError)) {
                            retriedWithCompressedPrompt = true;
                            postStatus("Prompt too long. Retrying with compressed context...");
                            String retryPrompt = buildRetryPrompt(question, searchResult, useSearch);
                            generation = llmClient.generateWithStats(getApplicationContext(), modelPath, retryPrompt, useGpu);
                        } else {
                            throw firstError;
                        }
                    }

                    String answer = generation.text;
                    if (retriedWithCompressedPrompt && answer != null && !answer.trim().isEmpty()) {
                        answer = answer.trim() + "\n\n_Note: Web context was automatically compressed because this local model has a small input limit._";
                    }
                    if (answer == null || answer.trim().isEmpty()) {
                        answer = "The local model returned an empty answer.";
                        if (searchResult.hasUsefulResults) answer += "\n\nSearch results were found, but the local model could not answer. Try a shorter question or a model with a larger context window.";
                    }

                    String runStats = buildRunStats(useSearch, effectiveSearchOptions, searchMs, generation, retriedWithCompressedPrompt, plannerGeneration, plannerMs);
                    output = new BotOutput(answer.trim(), searchResult, runStats);
                }
            } catch (Exception error) {
                output = new BotOutput("Could not answer with the selected local model.\nReason: " + friendlyModelError(error), null);
            }

            BotOutput finalOutput = output;
            mainHandler.post(() -> {
                addBotMessage(finalOutput.answer, finalOutput.searchResult, finalOutput.runStats);
                if (!finalOutput.runStats.trim().isEmpty()) {
                    modelStatusText.setText("Done. " + firstLine(finalOutput.runStats));
                }
                setLoading(false);
            });
        });
    }

    private String settingsSummary() {
        String search = ChatSettings.isSearchEnabled(this)
                ? " · Search " + ChatSettings.getMaxResults(this) + ", " + ChatSettings.describeRecent(this) + " · Weather: " + ChatSettings.getDefaultWeatherLocation(this)
                : " · Search off";
        return search;
    }

    private String buildAgentPlannerPrompt(String question) {
        String prompt = "You are a tool planner for an Android local AI assistant. " +
                "Return ONLY one compact JSON object. No markdown. No explanation. No <think>. " +
                "Available tools: " +
                "weather(location,date) for weather, rain, umbrella; " +
                "currency(amount,from,to) for money conversion and exchange rates; " +
                "market(symbol_or_asset,unit,currency) for stock, crypto, gold, silver, oil and commodity prices or comparisons; " +
                "calculator(expression) for arithmetic; " +
                "web_search(query) for general knowledge/news. " +
                "Important examples: 'How much 100 euro to Czech money' => {\"tool\":\"currency\",\"amount\":100,\"from\":\"EUR\",\"to\":\"CZK\"}. " +
                "'Should I take umbrella tomorrow?' => {\"tool\":\"weather\",\"date\":\"tomorrow\"}. " +
                "'Tesla stock price' => {\"tool\":\"market\",\"symbol\":\"TSLA\"}. " +
                "Question: " + limitText(question, 280);
        return limitText(prompt, 900);
    }

    private String cleanAgentPlan(String raw) {
        if (raw == null) return "";
        String noThinking = raw.replaceAll("(?is)<think>.*?</think>", " ").replaceAll("(?i)</?think>", " ").trim();
        Matcher json = Pattern.compile("(?s)\\{.*?\\}").matcher(noThinking);
        if (json.find()) {
            return limitText(json.group(), 500);
        }
        return limitText(noThinking, 500);
    }

    private String buildPrompt(String question, InternetSearchClient.SearchResult searchResult, boolean useSearch) {
        if (useSearch) {
            String context = limitText(searchResult.contextForPrompt, MAX_SEARCH_CONTEXT_CHARS);
            String prompt = "Answer using the compressed agentic tool/web context. " +
                    "The app first planned the needed tool, used structured tools when possible, otherwise searched DuckDuckGo and kept only relevant snippets because the local model has a small input limit. " +
                    "Use source numbers like [1], [2]. If evidence is weak, say so. " +
                    "Do not output <think> tags. Return only the final answer. " +
                    "Use fenced Markdown code blocks for code. Keep it short.\n\n" +
                    "WEB CONTEXT:\n" + context + "\n\n" +
                    "QUESTION:\n" + limitText(question, 500) + "\n\n" +
                    "FINAL ANSWER:";
            return limitText(prompt, MAX_LOCAL_PROMPT_CHARS);
        }
        String prompt = "Answer clearly and shortly. Do not output <think> tags. " +
                "Use fenced Markdown code blocks for code.\n\n" +
                "QUESTION:\n" + limitText(question, 800) + "\n\nFINAL ANSWER:";
        return limitText(prompt, MAX_LOCAL_PROMPT_CHARS);
    }

    private String buildRetryPrompt(String question, InternetSearchClient.SearchResult searchResult, boolean useSearch) {
        if (useSearch) {
            return "Answer shortly using this very small web context. Cite [1] if useful. " +
                    "No <think> tags.\n\n" +
                    limitText(searchResult.contextForPrompt, MAX_RETRY_CONTEXT_CHARS) +
                    "\n\nQuestion: " + limitText(question, 350) +
                    "\nAnswer:";
        }
        return "Answer shortly. No <think> tags.\nQuestion: " + limitText(question, 600) + "\nAnswer:";
    }

    private String limitText(String value, int maxChars) {
        if (value == null) return "";
        String clean = value.replaceAll("\\s+", " ").trim();
        if (maxChars <= 0 || clean.length() <= maxChars) return clean;
        return clean.substring(0, Math.max(1, maxChars - 35)).trim() + "\n[truncated to fit model input]";
    }

    private void addUserMessage(String message) {
        addMessageCard("You", message, R.drawable.bg_user_message, Gravity.END, false);
    }

    private void addBotMessage(String rawMessage, InternetSearchClient.SearchResult searchResult) {
        addBotMessage(rawMessage, searchResult, "");
    }

    private void addBotMessage(String rawMessage, InternetSearchClient.SearchResult searchResult, String runStats) {
        ChatParts parts = splitThinking(rawMessage == null ? "" : rawMessage);
        if (!parts.thinking.isEmpty() && ChatSettings.isShowReasoningEnabled(this)) {
            addMessageCard("Model thinking", parts.thinking, R.drawable.bg_think_message, Gravity.START, true);
        }
        String answer = parts.answer.isEmpty() ? rawMessage : parts.answer;
        addMessageCard("Bot", answer, R.drawable.bg_bot_message, Gravity.START, false);

        if (searchResult != null) {
            String title = searchResult.hasUsefulResults ? "Web sources used" : "Web search status";
            addMessageCard(title, searchResult.displayText, R.drawable.bg_sources_message, Gravity.START, true);
        }

        if (runStats != null && !runStats.trim().isEmpty()) {
            addMessageCard("Run statistics", runStats, R.drawable.bg_sources_message, Gravity.START, true);
        }
    }

    private void addMessageCard(String label, String body, int backgroundRes, int gravity, boolean secondary) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(gravity);
        LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
        );
        rowParams.setMargins(0, dp(6), 0, dp(6));
        row.setLayoutParams(rowParams);

        LinearLayout bubble = new LinearLayout(this);
        bubble.setOrientation(LinearLayout.VERTICAL);
        bubble.setBackground(ContextCompat.getDrawable(this, backgroundRes));
        bubble.setPadding(dp(12), dp(10), dp(12), dp(10));

        LinearLayout.LayoutParams bubbleParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
        );
        if (gravity == Gravity.END) {
            bubbleParams.setMargins(dp(32), 0, 0, 0);
        } else {
            bubbleParams.setMargins(0, 0, dp(32), 0);
        }
        bubble.setLayoutParams(bubbleParams);

        TextView title = new TextView(this);
        title.setText(label);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextSize(secondary ? 12 : 13);
        title.setTextColor(ContextCompat.getColor(this, secondary ? R.color.text_secondary : R.color.text_primary));
        bubble.addView(title);

        String safeBody = body == null || body.trim().isEmpty() ? "No content." : body.trim();
        boolean isThinking = label.toLowerCase(Locale.US).contains("thinking");
        boolean shouldFormatCode = ChatSettings.isCodeFormattingEnabled(this);
        if (shouldFormatCode) {
            renderFormattedMessage(bubble, safeBody, secondary, isThinking);
        } else {
            TextView text = createPlainTextView(safeBody, secondary, isThinking);
            bubble.addView(text);
        }

        row.addView(bubble);
        messageContainer.addView(row);
        chatScrollView.post(() -> chatScrollView.fullScroll(View.FOCUS_DOWN));
    }

    private void renderFormattedMessage(LinearLayout bubble, String body, boolean secondary, boolean isThinking) {
        List<MessageSegment> segments = splitCodeBlocks(body);
        boolean added = false;
        for (MessageSegment segment : segments) {
            String text = segment.text == null ? "" : segment.text.trim();
            if (text.isEmpty()) continue;
            added = true;
            if (segment.code) {
                bubble.addView(createCodeBlockView(text, segment.language));
            } else {
                bubble.addView(createPlainTextView(text, secondary, isThinking));
            }
        }
        if (!added) {
            bubble.addView(createPlainTextView("No content.", secondary, isThinking));
        }
    }

    private TextView createPlainTextView(String body, boolean secondary, boolean isThinking) {
        TextView text = new TextView(this);
        text.setTextSize(secondary ? 13 : 15);
        text.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
        text.setLinkTextColor(ContextCompat.getColor(this, R.color.primary));
        text.setLineSpacing(0, 1.08f);
        if (isThinking) {
            text.setTypeface(Typeface.MONOSPACE);
        }
        SpanResult spanResult = applyInlineCodeAndMarkdownLinks(body);
        text.setText(spanResult.text);
        if (spanResult.hasLinks) {
            text.setMovementMethod(LinkMovementMethod.getInstance());
            text.setTextIsSelectable(false);
        } else {
            text.setTextIsSelectable(true);
        }
        return text;
    }

    private View createCodeBlockView(String code, String language) {
        LinearLayout codeBox = new LinearLayout(this);
        codeBox.setOrientation(LinearLayout.VERTICAL);
        codeBox.setBackground(ContextCompat.getDrawable(this, R.drawable.bg_code_block));
        codeBox.setPadding(dp(10), dp(8), dp(10), dp(8));
        LinearLayout.LayoutParams boxParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
        );
        boxParams.setMargins(0, dp(8), 0, dp(8));
        codeBox.setLayoutParams(boxParams);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        TextView langView = new TextView(this);
        String lang = language == null || language.trim().isEmpty() ? "code" : language.trim();
        langView.setText(lang);
        langView.setTextColor(ContextCompat.getColor(this, R.color.code_header_text));
        langView.setTextSize(12);
        langView.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams langParams = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        langView.setLayoutParams(langParams);

        TextView copyView = new TextView(this);
        copyView.setText("Copy");
        copyView.setTextColor(ContextCompat.getColor(this, R.color.primary));
        copyView.setTextSize(12);
        copyView.setTypeface(Typeface.DEFAULT_BOLD);
        copyView.setPadding(dp(10), dp(4), dp(10), dp(4));
        copyView.setOnClickListener(view -> copyToClipboard(code));

        header.addView(langView);
        header.addView(copyView);

        TextView codeText = new TextView(this);
        codeText.setText(code.trim());
        codeText.setTextColor(ContextCompat.getColor(this, R.color.code_text));
        codeText.setTextSize(13);
        codeText.setTypeface(Typeface.MONOSPACE);
        codeText.setLineSpacing(0, 1.05f);
        codeText.setTextIsSelectable(true);
        codeText.setHorizontallyScrolling(true);

        HorizontalScrollView horizontalScrollView = new HorizontalScrollView(this);
        horizontalScrollView.setFillViewport(false);
        horizontalScrollView.setHorizontalScrollBarEnabled(true);
        horizontalScrollView.addView(codeText);

        codeBox.addView(header);
        codeBox.addView(horizontalScrollView);
        return codeBox;
    }

    private List<MessageSegment> splitCodeBlocks(String raw) {
        List<MessageSegment> segments = new ArrayList<>();
        if (raw == null || raw.isEmpty()) return segments;

        int cursor = 0;
        while (cursor < raw.length()) {
            int open = raw.indexOf("```", cursor);
            if (open < 0) {
                segments.add(new MessageSegment(false, "", raw.substring(cursor)));
                break;
            }
            if (open > cursor) {
                segments.add(new MessageSegment(false, "", raw.substring(cursor, open)));
            }

            int contentStart = open + 3;
            int close = raw.indexOf("```", contentStart);
            String block;
            if (close < 0) {
                block = raw.substring(contentStart);
                cursor = raw.length();
            } else {
                block = raw.substring(contentStart, close);
                cursor = close + 3;
            }

            String language = "";
            String code = block;
            String trimmedStart = block.replaceFirst("^\\s+", "");
            int firstNewLine = trimmedStart.indexOf('\n');
            if (firstNewLine > 0) {
                String possibleLanguage = trimmedStart.substring(0, firstNewLine).trim();
                if (possibleLanguage.matches("[A-Za-z0-9_+.#-]{1,24}")) {
                    language = possibleLanguage;
                    code = trimmedStart.substring(firstNewLine + 1);
                }
            }
            segments.add(new MessageSegment(true, language, code));
        }
        return segments;
    }


    private SpanResult applyInlineCodeAndMarkdownLinks(String rawText) {
        String input = rawText == null ? "" : rawText;
        SpannableStringBuilder builder = new SpannableStringBuilder();
        List<int[]> codeRanges = new ArrayList<>();
        boolean hasLinks = false;

        Pattern linkPattern = Pattern.compile("\\[([^\\]\\n]{1,180})\\]\\((https?://[^\\s)]+)\\)");
        Matcher linkMatcher = linkPattern.matcher(input);
        int cursor = 0;
        while (linkMatcher.find()) {
            appendWithInlineCodeTracking(builder, input.substring(cursor, linkMatcher.start()), codeRanges);
            int start = builder.length();
            String label = linkMatcher.group(1).trim();
            String url = linkMatcher.group(2).trim();
            builder.append(label.isEmpty() ? "Open source" : label);
            int end = builder.length();
            builder.setSpan(new ClickableSpan() {
                @Override
                public void onClick(View widget) {
                    openWebPage(url);
                }

                @Override
                public void updateDrawState(TextPaint ds) {
                    super.updateDrawState(ds);
                    ds.setUnderlineText(true);
                    ds.setColor(ContextCompat.getColor(ChatActivity.this, R.color.primary));
                }
            }, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            hasLinks = true;
            cursor = linkMatcher.end();
        }
        appendWithInlineCodeTracking(builder, input.substring(cursor), codeRanges);

        SpannableString spannable = new SpannableString(builder);
        for (int[] range : codeRanges) {
            applyInlineCodeStyle(spannable, range[0], range[1]);
        }
        return new SpanResult(spannable, hasLinks);
    }

    private void appendWithInlineCodeTracking(SpannableStringBuilder builder, String text, List<int[]> codeRanges) {
        String value = text == null ? "" : text;
        Pattern codePattern = Pattern.compile("`([^`\\n]+)`");
        Matcher matcher = codePattern.matcher(value);
        int cursor = 0;
        while (matcher.find()) {
            builder.append(value, cursor, matcher.start());
            int start = builder.length();
            builder.append(value, matcher.start(), matcher.end());
            int end = builder.length();
            codeRanges.add(new int[]{start, end});
            cursor = matcher.end();
        }
        builder.append(value.substring(cursor));
    }

    private void applyInlineCodeStyle(SpannableString spannable, int start, int end) {
        if (start < 0 || end > spannable.length() || start >= end) return;
        spannable.setSpan(new TypefaceSpan("monospace"), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        spannable.setSpan(new StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        spannable.setSpan(new BackgroundColorSpan(ContextCompat.getColor(this, R.color.inline_code_bg)), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        spannable.setSpan(new ForegroundColorSpan(ContextCompat.getColor(this, R.color.code_text)), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    private void openWebPage(String url) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            startActivity(intent);
        } catch (Exception error) {
            Toast.makeText(this, "Could not open source link", Toast.LENGTH_SHORT).show();
        }
    }

    private void copyToClipboard(String code) {
        ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard != null) {
            clipboard.setPrimaryClip(ClipData.newPlainText("code", code == null ? "" : code.trim()));
            Toast.makeText(this, "Code copied", Toast.LENGTH_SHORT).show();
        }
    }

    private ChatParts splitThinking(String raw) {
        if (raw == null) return new ChatParts("", "");
        StringBuilder thinking = new StringBuilder();
        Matcher matcher = Pattern.compile("(?is)<think>(.*?)</think>").matcher(raw);
        while (matcher.find()) {
            String chunk = matcher.group(1).trim();
            if (!chunk.isEmpty()) {
                if (thinking.length() > 0) thinking.append("\n\n");
                thinking.append(chunk);
            }
        }

        String answer = raw.replaceAll("(?is)<think>.*?</think>", "").trim();
        String lower = answer.toLowerCase(Locale.US);
        int openThink = lower.indexOf("<think>");
        if (openThink >= 0) {
            String before = answer.substring(0, openThink).trim();
            String after = answer.substring(openThink + "<think>".length()).trim();
            if (!after.isEmpty()) {
                if (thinking.length() > 0) thinking.append("\n\n");
                thinking.append(after);
            }
            answer = before;
        }
        answer = answer.replaceAll("(?i)</think>", "").trim();
        answer = answer.replaceFirst("(?is)^final answer:\\s*", "").trim();
        return new ChatParts(thinking.toString().trim(), answer);
    }

    private void setLoading(boolean loading) {
        progressBar.setVisibility(loading ? View.VISIBLE : View.GONE);
        boolean modelReady = loadedModelPath != null && !loadedModelPath.isEmpty() && !modelLoadInProgress;
        sendButton.setEnabled(!loading && !localModels.isEmpty() && modelReady);
        settingsButton.setEnabled(!loading);
    }

    private void postStatus(String message) {
        if (message == null || message.trim().isEmpty()) return;
        mainHandler.post(() -> modelStatusText.setText(message.trim()));
    }

    private String buildRunStats(
            boolean useSearch,
            InternetSearchClient.SearchOptions searchOptions,
            long searchMs,
            LiteRtGemmaClient.GenerationResult generation,
            boolean retriedWithCompressedPrompt,
            LiteRtGemmaClient.GenerationResult plannerGeneration,
            long plannerMs
    ) {
        StringBuilder stats = new StringBuilder();
        if (useSearch) {
            if (plannerGeneration != null) {
                stats.append("Planner: ")
                        .append(plannerGeneration.estimatedOutputTokens).append(" estimated output tokens, ")
                        .append(formatSeconds(plannerMs > 0 ? plannerMs : plannerGeneration.elapsedMs)).append(" s, ")
                        .append(String.format(Locale.US, "%.2f", plannerGeneration.tokensPerSecond))
                        .append(" token/s\n");
            } else {
                stats.append("Planner: deterministic fallback\n");
            }
            stats.append("Search: max results ").append(searchOptions.maxResults)
                    .append(", ").append(searchOptions.describeTimeLimit())
                    .append(", ").append(formatSeconds(searchMs)).append(" s\n");
        } else {
            stats.append("Search: disabled\n");
        }
        if (generation != null) {
            stats.append("Generation: ")
                    .append(generation.estimatedOutputTokens).append(" estimated output tokens, ")
                    .append(formatSeconds(generation.elapsedMs)).append(" s, ")
                    .append(String.format(Locale.US, "%.2f", generation.tokensPerSecond))
                    .append(" token/s");
        }
        if (retriedWithCompressedPrompt) {
            stats.append("\nRetry: compressed context was used after an input-token-limit error.");
        }
        stats.append("\nNote: token count is estimated from returned text because LiteRT-LM does not expose exact token counts here.");
        return stats.toString().trim();
    }

    private String formatSeconds(long elapsedMs) {
        return String.format(Locale.US, "%.2f", elapsedMs / 1000.0);
    }

    private String firstLine(String value) {
        if (value == null) return "";
        int index = value.indexOf('\n');
        return index >= 0 ? value.substring(0, index) : value;
    }

    private boolean isInputTooLongError(Exception error) {
        String message = safeMessage(error).toLowerCase(Locale.US);
        return message.contains("input token") ||
                message.contains("too long") ||
                message.contains("maximum number of tokens") ||
                message.contains("max tokens") ||
                message.contains("exceed");
    }

    private String friendlyModelError(Exception error) {
        if (isInputTooLongError(error)) {
            return "The selected local model has a small context window. The app now compresses web context and retries automatically, but this question/context still exceeded the limit. Try a shorter question or disable Agentic internet search.";
        }
        return safeMessage(error);
    }

    private String safeMessage(Exception error) {
        String message = error.getMessage();
        return message == null || message.trim().isEmpty() ? error.getClass().getSimpleName() : message;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
