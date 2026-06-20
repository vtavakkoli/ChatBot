package ai.chatbot.litert;

import android.content.Intent;
import android.os.Bundle;
import android.view.inputmethod.EditorInfo;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.EdgeToEdge;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

public class SettingsActivity extends AppCompatActivity {
    private Spinner localModelSpinner;
    private Spinner recentSpinner;
    private TextView settingsStatusText;
    private CheckBox searchCheckBox;
    private CheckBox gpuCheckBox;
    private CheckBox showReasoningCheckBox;
    private CheckBox formatCodeCheckBox;
    private EditText maxResultsInput;
    private EditText weatherLocationInput;
    private ArrayAdapter<String> modelAdapter;

    private final List<ModelInfo> localModels = new ArrayList<>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        EdgeToEdge.enable(this);
        setContentView(R.layout.activity_settings);

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.settingsRoot), (view, insets) -> {
            Insets systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            view.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom);
            return insets;
        });

        localModelSpinner = findViewById(R.id.localModelSpinner);
        recentSpinner = findViewById(R.id.recentSpinner);
        settingsStatusText = findViewById(R.id.settingsStatusText);
        searchCheckBox = findViewById(R.id.searchCheckBox);
        gpuCheckBox = findViewById(R.id.gpuCheckBox);
        showReasoningCheckBox = findViewById(R.id.showReasoningCheckBox);
        formatCodeCheckBox = findViewById(R.id.formatCodeCheckBox);
        maxResultsInput = findViewById(R.id.maxResultsInput);
        weatherLocationInput = findViewById(R.id.weatherLocationInput);
        Button refreshLocalButton = findViewById(R.id.refreshLocalButton);
        Button saveButton = findViewById(R.id.saveSettingsButton);
        Button openChatButton = findViewById(R.id.openChatButton);
        Button repositoryButton = findViewById(R.id.repositoryButton);

        modelAdapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, new ArrayList<>());
        modelAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        localModelSpinner.setAdapter(modelAdapter);

        ArrayAdapter<String> recentAdapter = new ArrayAdapter<>(
                this,
                android.R.layout.simple_spinner_item,
                new String[]{"Any time", "Past day", "Past week", "Past month", "Past year"}
        );
        recentAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        recentSpinner.setAdapter(recentAdapter);

        weatherLocationInput.setOnEditorActionListener((textView, actionId, keyEvent) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                saveSettings(false);
                return true;
            }
            return false;
        });

        maxResultsInput.setOnEditorActionListener((textView, actionId, keyEvent) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                saveSettings(false);
                return true;
            }
            return false;
        });

        refreshLocalButton.setOnClickListener(view -> loadLocalModelList());
        saveButton.setOnClickListener(view -> saveSettings(true));
        openChatButton.setOnClickListener(view -> {
            saveSettings(false);
            Intent intent = new Intent(this, ChatActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(intent);
        });
        repositoryButton.setOnClickListener(view -> startActivity(new Intent(this, RepositoryActivity.class)));

        loadSettingsToUi();
        loadLocalModelList();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (modelAdapter != null) {
            loadLocalModelList();
        }
    }

    private void loadSettingsToUi() {
        searchCheckBox.setChecked(ChatSettings.isSearchEnabled(this));
        gpuCheckBox.setChecked(ChatSettings.isGpuEnabled(this));
        showReasoningCheckBox.setChecked(ChatSettings.isShowReasoningEnabled(this));
        formatCodeCheckBox.setChecked(ChatSettings.isCodeFormattingEnabled(this));
        maxResultsInput.setText(String.valueOf(ChatSettings.getMaxResults(this)));
        weatherLocationInput.setText(ChatSettings.getDefaultWeatherLocation(this));
        recentSpinner.setSelection(ChatSettings.getRecentIndex(this));
    }

    private void loadLocalModelList() {
        localModels.clear();
        localModels.addAll(LocalModelStore.listLocalModels(this));

        modelAdapter.clear();
        if (localModels.isEmpty()) {
            modelAdapter.add("No local .litertlm model found");
            modelAdapter.notifyDataSetChanged();
            settingsStatusText.setText("Download a .litertlm model from Model Repository first. Chat will auto-load the selected model when you open it.");
            localModelSpinner.setEnabled(false);
            return;
        }

        for (ModelInfo model : localModels) {
            modelAdapter.add(model.shortName() + "\n" + model.localPath);
        }
        modelAdapter.notifyDataSetChanged();
        localModelSpinner.setEnabled(true);

        int selectedIndex = 0;
        String savedPath = ChatSettings.getLastModelPath(this);
        for (int i = 0; i < localModels.size(); i++) {
            if (savedPath != null && savedPath.equals(localModels.get(i).localPath)) {
                selectedIndex = i;
                break;
            }
        }
        localModelSpinner.setSelection(selectedIndex);
        ModelInfo selected = localModels.get(selectedIndex);
        settingsStatusText.setText("Selected model will load automatically in chat:\n" + selected.localPath);
    }

    private void saveSettings(boolean showToast) {
        if (!localModels.isEmpty()) {
            int index = localModelSpinner.getSelectedItemPosition();
            if (index >= 0 && index < localModels.size()) {
                ModelInfo selected = localModels.get(index);
                if (selected.localPath != null && new File(selected.localPath).exists()) {
                    ChatSettings.setLastModelPath(this, selected.localPath);
                }
            }
        }

        ChatSettings.setSearchEnabled(this, searchCheckBox.isChecked());
        ChatSettings.setGpuEnabled(this, gpuCheckBox.isChecked());
        ChatSettings.setShowReasoningEnabled(this, showReasoningCheckBox.isChecked());
        ChatSettings.setCodeFormattingEnabled(this, formatCodeCheckBox.isChecked());
        ChatSettings.setMaxResults(this, readMaxResults());
        ChatSettings.setDefaultWeatherLocation(this, weatherLocationInput.getText().toString());
        ChatSettings.setRecentCode(this, ChatSettings.recentCodeFromIndex(recentSpinner.getSelectedItemPosition()));

        maxResultsInput.setText(String.valueOf(ChatSettings.getMaxResults(this)));
        settingsStatusText.setText(buildStatusSummary());
        if (showToast) {
            Toast.makeText(this, "Settings saved. Chat will auto-load the selected model.", Toast.LENGTH_SHORT).show();
        }
    }

    private int readMaxResults() {
        try {
            return ChatSettings.clampMaxResults(Integer.parseInt(maxResultsInput.getText().toString().trim()));
        } catch (Exception ignored) {
            return ChatSettings.DEFAULT_MAX_RESULTS;
        }
    }

    private String buildStatusSummary() {
        String modelLine = "No model selected";
        if (!localModels.isEmpty()) {
            int index = localModelSpinner.getSelectedItemPosition();
            if (index >= 0 && index < localModels.size()) {
                modelLine = localModels.get(index).fileName;
            }
        }
        String searchLine = ChatSettings.isSearchEnabled(this)
                ? "Internet search on, max " + ChatSettings.getMaxResults(this) + ", " + ChatSettings.describeRecent(this)
                : "Internet search off";
        String weatherLine = "Weather default location: " + ChatSettings.getDefaultWeatherLocation(this);
        String runtimeLine = ChatSettings.isGpuEnabled(this) ? "Runtime: GPU" : "Runtime: CPU";
        return "Saved. " + modelLine + "\n" + runtimeLine + "\n" + searchLine + "\n" + weatherLine;
    }
}
