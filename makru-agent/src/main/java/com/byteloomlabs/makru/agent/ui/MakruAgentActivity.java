package com.byteloomlabs.makru.agent.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Bundle;
import android.os.Environment;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;

import com.byteloomlabs.makru.agent.core.AgentLoop;
import com.byteloomlabs.makru.agent.model.ProviderConfig;
import com.byteloomlabs.makru.agent.provider.AiProvider;
import com.byteloomlabs.makru.agent.provider.ProviderFactory;
import com.byteloomlabs.makru.agent.settings.AgentSettings;
import com.byteloomlabs.makru.agent.tools.ProjectTools;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Makru AI agent screen (step 2): pick a project, configure an AI provider,
 * give an instruction, approve the plan, watch the loop work.
 *
 * Programmatic views only (no XML layouts), Material theme from the
 * manifest, same style as MakruPreviewActivity. The agent loop runs on a
 * background thread; plan approval blocks that thread on a latch until the
 * user taps Approve or Reject.
 *
 * Projects live where the IDE keeps them: external storage +
 * "CodeOnTheGoProjects" (Environment.PROJECTS_FOLDER in the common module).
 * The older "AndroidIDEProjects" folder is also listed when it exists, so
 * projects from an upstream install still show up.
 */
public class MakruAgentActivity extends Activity {

	private static final String PROJECTS_FOLDER = "CodeOnTheGoProjects";
	private static final String LEGACY_PROJECTS_FOLDER = "AndroidIDEProjects";

	private AgentSettings settings;

	private Spinner projectSpinner;
	private TextView projectPathView;
	private EditText newProjectInput;
	private final List<File> projectFiles = new ArrayList<>();

	private Spinner providerSpinner;
	private EditText baseUrlInput;
	private EditText modelInput;
	private EditText apiKeyInput;
	private EditText costLimitInput;
	private Button testButton;
	private String lastProviderType = "";
	private boolean initializing = true;

	private EditText instructionInput;
	private Button sendButton;
	private Button stopButton;
	private volatile AgentLoop currentLoop;
	private TextView logView;
	private ScrollView logScroll;

	private volatile boolean running;
	private volatile CountDownLatch planLatch;
	private volatile boolean planApproved;
	private AlertDialog planDialog;

	@Override
	protected void onCreate(Bundle savedInstanceState) {
		super.onCreate(savedInstanceState);
		settings = new AgentSettings(this);

		LinearLayout root = new LinearLayout(this);
		root.setOrientation(LinearLayout.VERTICAL);

		TextView title = new TextView(this);
		title.setText("Makru AI Agent");
		title.setTextSize(18f);
		title.setPadding(dp(16), dp(12), dp(16), dp(4));
		root.addView(title);

		ScrollView formScroll = new ScrollView(this);
		LinearLayout form = new LinearLayout(this);
		form.setOrientation(LinearLayout.VERTICAL);
		form.setPadding(dp(16), dp(4), dp(16), dp(12));
		formScroll.addView(form);
		root.addView(formScroll, new LinearLayout.LayoutParams(
				ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

		buildProjectSection(form);
		buildSettingsSection(form);
		buildChatSection(form);

		logView = new TextView(this);
		logView.setTextSize(12f);
		logView.setPadding(dp(12), dp(8), dp(12), dp(8));
		logScroll = new ScrollView(this);
		logScroll.addView(logView);
		root.addView(logScroll, new LinearLayout.LayoutParams(
				ViewGroup.LayoutParams.MATCH_PARENT, dp(220)));

		setContentView(root);

		loadSettingsIntoForm();
		refreshProjects(settings.getProjectPath());
		initializing = false;
		appendLog("Ready. Project বেছে নিন, provider সেট করুন, তারপর instruction দিন।");
		if (settings.hasStoredApiKey(lastProviderType)
				&& settings.getApiKey(lastProviderType).isEmpty()) {
			appendLog("সতর্কতা: আগের API key পড়া যাচ্ছে না (Keystore বদলে গেছে?)"
					+ " — key আবার দিয়ে Save করুন।");
		}
	}

	@Override
	protected void onDestroy() {
		AgentLoop loop = currentLoop;
		if (loop != null) {
			loop.cancel();
		}
		// Never leave the loop thread blocked on a dialog that is gone.
		CountDownLatch latch = planLatch;
		if (latch != null) {
			planApproved = false;
			latch.countDown();
		}
		if (planDialog != null) {
			planDialog.dismiss();
			planDialog = null;
		}
		super.onDestroy();
	}

	// ------------------------------------------------------------------ UI

	private void buildProjectSection(LinearLayout form) {
		form.addView(sectionLabel("Project"));
		projectSpinner = new Spinner(this);
		projectSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
			@Override
			public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
				File selected = selectedProject();
				projectPathView.setText(selected == null
						? "কোনো project নেই — নিচে নতুন folder বানান।"
						: selected.getAbsolutePath());
				if (!initializing && selected != null) {
					settings.setProjectPath(selected.getAbsolutePath());
				}
			}

			@Override
			public void onNothingSelected(AdapterView<?> parent) {
				projectPathView.setText("");
			}
		});
		form.addView(projectSpinner);

		projectPathView = new TextView(this);
		projectPathView.setTextSize(12f);
		form.addView(projectPathView);

		LinearLayout row = horizontalRow();
		newProjectInput = new EditText(this);
		newProjectInput.setHint("New project folder name");
		newProjectInput.setSingleLine(true);
		row.addView(newProjectInput, new LinearLayout.LayoutParams(
				0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
		row.addView(makeButton("Create", v -> createProject()));
		row.addView(makeButton("Refresh", v -> {
			File selected = selectedProject();
			refreshProjects(selected == null ? "" : selected.getAbsolutePath());
		}));
		form.addView(row);
	}

	private void buildSettingsSection(LinearLayout form) {
		form.addView(sectionLabel("AI Provider Settings"));

		providerSpinner = new Spinner(this);
		List<String> labels = new ArrayList<>();
		for (String type : ProviderConfig.TYPES) {
			labels.add(ProviderConfig.displayName(type));
		}
		ArrayAdapter<String> adapter = new ArrayAdapter<>(this,
				android.R.layout.simple_spinner_item, labels);
		adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
		providerSpinner.setAdapter(adapter);
		providerSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
			@Override
			public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
				String type = selectedProviderType();
				if (!initializing && !type.equals(lastProviderType)) {
					// Save the outgoing provider's form under ITS type, then
					// reload the incoming provider's own saved base/model/key
					// (per-provider storage; defaults when never saved).
					String error = settings.save(lastProviderType,
							baseUrlInput.getText().toString().trim(),
							modelInput.getText().toString().trim(),
							apiKeyInput.getText().toString().trim(),
							parseCostLimit());
					if (error != null) {
						appendLog(error);
					}
					loadProviderIntoForm(type);
				}
				lastProviderType = type;
			}

			@Override
			public void onNothingSelected(AdapterView<?> parent) {
			}
		});
		form.addView(providerSpinner);

		baseUrlInput = labeledInput(form, "Base URL", "https://…");
		baseUrlInput.setInputType(InputType.TYPE_CLASS_TEXT
				| InputType.TYPE_TEXT_VARIATION_URI);
		modelInput = labeledInput(form, "Model", "model name");
		apiKeyInput = labeledInput(form, "API Key (Keystore-এ encrypted থাকে)", "API key");
		apiKeyInput.setInputType(InputType.TYPE_CLASS_TEXT
				| InputType.TYPE_TEXT_VARIATION_PASSWORD);
		costLimitInput = labeledInput(form, "Cost limit (tokens, এক run-এ সর্বোচ্চ)",
				String.valueOf(AgentSettings.DEFAULT_COST_LIMIT_TOKENS));
		costLimitInput.setInputType(InputType.TYPE_CLASS_NUMBER);

		LinearLayout row = horizontalRow();
		row.addView(makeButton("Save", v -> {
			String error = saveSettingsFromForm();
			appendLog(error == null ? "Settings saved." : error);
		}));
		testButton = makeButton("Test connection", v -> testConnection());
		row.addView(testButton);
		form.addView(row);

		TextView notes = new TextView(this);
		notes.setTextSize(12f);
		notes.setPadding(0, dp(8), 0, 0);
		notes.setText("নোট: Agent loop চালাতে provider/model-এর tool-calling"
				+ " (function calling) লাগবে; না থাকলে শুধু chat হবে, file"
				+ " বদলাবে না।\n"
				+ "Privacy: আপনার code আর instruction provider-এর server-এ"
				+ " যাবে — যেই provider-কে বিশ্বাস করেন শুধু তাকেই key দিন।"
				+ " API key ফোনের Keystore দিয়ে encrypted থাকে, কোথাও পাঠানো হয় না।\n"
				+ "Note: the agent loop needs a tool-calling model; without it"
				+ " you get chat only. Your code is sent to the provider's"
				+ " server. Local (on-phone) model is not in this build —"
				+ " লোকাল মডেল এই build-এ নেই।");
		form.addView(notes);
	}

	private void buildChatSection(LinearLayout form) {
		form.addView(sectionLabel("Instruction"));
		instructionInput = new EditText(this);
		instructionInput.setHint("কী বানাতে/বদলাতে চান লিখুন…"
				+ " (e.g. Add a login screen with email and password)");
		instructionInput.setInputType(InputType.TYPE_CLASS_TEXT
				| InputType.TYPE_TEXT_FLAG_MULTI_LINE);
		instructionInput.setGravity(Gravity.TOP);
		instructionInput.setMinLines(3);
		form.addView(instructionInput);

		sendButton = makeButton("Send — Agent চালান", v -> startAgentRun());
		form.addView(sendButton);
		stopButton = makeButton("Stop — বন্ধ করুন", v -> stopAgentRun());
		stopButton.setEnabled(false);
		form.addView(stopButton);
	}

	private void stopAgentRun() {
		AgentLoop loop = currentLoop;
		if (loop != null) {
			appendLog("Stop চাপা হয়েছে — run বন্ধ হচ্ছে…");
			loop.cancel();
		}
		// Also release a pending plan dialog as rejected.
		CountDownLatch latch = planLatch;
		if (latch != null) {
			planApproved = false;
			latch.countDown();
		}
	}

	// ------------------------------------------------------------- projects

	private File projectsRoot() {
		return new File(Environment.getExternalStorageDirectory(), PROJECTS_FOLDER);
	}

	private void refreshProjects(String selectPath) {
		projectFiles.clear();
		List<String> names = new ArrayList<>();
		File root = projectsRoot();
		addProjectFolders(root, "", names);
		File legacy = new File(Environment.getExternalStorageDirectory(),
				LEGACY_PROJECTS_FOLDER);
		if (!legacy.equals(root)) {
			addProjectFolders(legacy, " (" + LEGACY_PROJECTS_FOLDER + ")", names);
		}
		if (names.isEmpty()) {
			names.add("(কোনো project folder নেই)");
		}
		ArrayAdapter<String> adapter = new ArrayAdapter<>(this,
				android.R.layout.simple_spinner_item, names);
		adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
		projectSpinner.setAdapter(adapter);

		int selectIndex = 0;
		for (int i = 0; i < projectFiles.size(); i++) {
			if (projectFiles.get(i).getAbsolutePath().equals(selectPath)) {
				selectIndex = i;
				break;
			}
		}
		if (!projectFiles.isEmpty()) {
			projectSpinner.setSelection(selectIndex);
			projectPathView.setText(projectFiles.get(selectIndex).getAbsolutePath());
		} else {
			projectPathView.setText("কোনো project নেই — " + root.getAbsolutePath()
					+ " -এ folder বানান বা নিচে নতুন project তৈরি করুন।"
					+ " (Storage permission না থাকলে list খালি দেখাবে।)");
		}
	}

	private void addProjectFolders(File root, String suffix, List<String> names) {
		File[] children = root.listFiles();
		if (children == null) {
			return;
		}
		Arrays.sort(children, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
		for (File child : children) {
			if (child.isDirectory() && !child.getName().startsWith(".")) {
				projectFiles.add(child);
				names.add(child.getName() + suffix);
			}
		}
	}

	private File selectedProject() {
		int position = projectSpinner.getSelectedItemPosition();
		if (position < 0 || position >= projectFiles.size()) {
			return null;
		}
		return projectFiles.get(position);
	}

	private void createProject() {
		String name = newProjectInput.getText().toString().trim();
		if (name.isEmpty() || name.contains("/") || name.contains("\\")
				|| name.equals(".") || name.equals("..")) {
			appendLog("Project name ঠিক নয়: শুধু folder-এর নাম দিন, / ছাড়া।");
			return;
		}
		File folder = new File(projectsRoot(), name);
		if (folder.isDirectory()) {
			appendLog("Folder আগেই আছে: " + folder.getAbsolutePath());
		} else if (!folder.mkdirs()) {
			appendLog("Folder বানানো গেল না: " + folder.getAbsolutePath()
					+ " (storage permission আছে তো?)");
			return;
		} else {
			appendLog("Project folder তৈরি: " + folder.getAbsolutePath());
		}
		newProjectInput.setText("");
		refreshProjects(folder.getAbsolutePath());
		settings.setProjectPath(folder.getAbsolutePath());
	}

	// ------------------------------------------------------------- settings

	private String selectedProviderType() {
		int position = providerSpinner.getSelectedItemPosition();
		if (position < 0 || position >= ProviderConfig.TYPES.length) {
			return ProviderConfig.TYPES.length == 0 ? "" : ProviderConfig.TYPES[0];
		}
		return ProviderConfig.TYPES[position];
	}

	private void loadSettingsIntoForm() {
		String savedType = settings.getProviderType();
		int typeIndex = 0;
		for (int i = 0; i < ProviderConfig.TYPES.length; i++) {
			if (ProviderConfig.TYPES[i].equals(savedType)) {
				typeIndex = i;
				break;
			}
		}
		providerSpinner.setSelection(typeIndex);
		lastProviderType = selectedProviderType();

		loadProviderIntoForm(lastProviderType);
		costLimitInput.setText(String.valueOf(settings.getCostLimitTokens()));
	}

	private void loadProviderIntoForm(String type) {
		String baseUrl = settings.getBaseUrl(type);
		baseUrlInput.setText(baseUrl.isEmpty()
				? ProviderConfig.defaultBaseUrl(type) : baseUrl);
		String model = settings.getModel(type);
		modelInput.setText(model.isEmpty()
				? ProviderConfig.defaultModel(type) : model);
		apiKeyInput.setText(settings.getApiKey(type));
	}

	private long parseCostLimit() {
		try {
			long value = Long.parseLong(costLimitInput.getText().toString().trim());
			return value > 0 ? value : AgentSettings.DEFAULT_COST_LIMIT_TOKENS;
		} catch (NumberFormatException e) {
			return AgentSettings.DEFAULT_COST_LIMIT_TOKENS;
		}
	}

	/** @return null on success, otherwise an error line for the log. */
	private String saveSettingsFromForm() {
		return settings.save(
				selectedProviderType(),
				baseUrlInput.getText().toString().trim(),
				modelInput.getText().toString().trim(),
				apiKeyInput.getText().toString().trim(),
				parseCostLimit());
	}

	private ProviderConfig configFromForm() {
		return new ProviderConfig(
				selectedProviderType(),
				baseUrlInput.getText().toString().trim(),
				apiKeyInput.getText().toString().trim(),
				modelInput.getText().toString().trim());
	}

	private void testConnection() {
		ProviderConfig config = configFromForm();
		String type = selectedProviderType();
		String model = modelInput.getText().toString().trim();
		testButton.setEnabled(false);
		appendLog("Testing connection… (" + ProviderConfig.displayName(type)
				+ ", model " + model + ")");
		new Thread(() -> {
			try {
				AiProvider provider = ProviderFactory.create(config);
				Object result = provider.testConnection();
				boolean toolCalling = provider.supportsToolCalling();
				appendLog("Test connection: " + result
						+ " | tool-calling API: " + (toolCalling
								? "supported by this provider type (the model itself"
										+ " was not verified to call tools)"
								: "NO — chat only"));
			} catch (Throwable t) {
				appendLog("Test connection FAIL: " + t);
			} finally {
				runOnUiThread(() -> testButton.setEnabled(true));
			}
		}, "makru-agent-test").start();
	}

	// -------------------------------------------------------------- agent

	private void startAgentRun() {
		if (running) {
			return;
		}
		File project = selectedProject();
		if (project == null || !project.isDirectory()) {
			appendLog("আগে একটা project বেছে নিন বা নতুন folder বানান।");
			return;
		}
		String instruction = instructionInput.getText().toString().trim();
		if (instruction.isEmpty()) {
			appendLog("Instruction লিখুন আগে।");
			return;
		}
		ProviderConfig config = configFromForm();
		String type = selectedProviderType();
		String model = modelInput.getText().toString().trim();
		String apiKey = apiKeyInput.getText().toString().trim();
		if (model.isEmpty()) {
			appendLog("Model name দিন আগে।");
			return;
		}
		if (apiKey.isEmpty()) {
			appendLog("সতর্কতা: API key খালি — বেশিরভাগ provider reject করবে।");
		}
		String saveError = saveSettingsFromForm();
		if (saveError != null) {
			appendLog(saveError);
		}
		settings.setProjectPath(project.getAbsolutePath());

		running = true;
		sendButton.setEnabled(false);
		stopButton.setEnabled(true);
		appendLog("— Run শুরু: " + project.getName() + " | "
				+ ProviderConfig.displayName(type) + " / " + model
				+ " | cost limit " + parseCostLimit() + " tokens");
		appendLog("Instruction: " + instruction);

		long costLimit = parseCostLimit();
		new Thread(() -> {
			try {
				AiProvider provider = ProviderFactory.create(config);
				if (!provider.supportsToolCalling()) {
					appendLog("সতর্কতা: এই provider type-এ tool-calling নেই"
							+ " — chat-only উত্তর আসবে, file বদলাবে না।");
				}
				ProjectTools tools = new ProjectTools(project, getFilesDir());
				AgentLoop loop = new AgentLoop(provider, tools, model,
						costLimit, new AgentLoop.Listener() {
					@Override
					public void onEvent(String type, String text) {
						appendLog("[" + type + "] " + text);
					}

					@Override
					public boolean approvePlan(String plan) {
						return askPlanApproval(plan);
					}
				});
				currentLoop = loop;
				File pictures = getExternalFilesDir(Environment.DIRECTORY_PICTURES);
				appendLog(LatestPreviewScreenshot.wireIntoLoop(
						loop, pictures, getFilesDir()));
				String summary = loop.run(instruction);
				appendLog("— শেষ। Summary:\n" + summary);
			} catch (Throwable t) {
				appendLog("ERROR: " + t);
			} finally {
				running = false;
				currentLoop = null;
				runOnUiThread(() -> {
					sendButton.setEnabled(true);
					stopButton.setEnabled(false);
				});
			}
		}, "makru-agent-loop").start();
	}

	/**
	 * Called on the loop thread. Shows the plan and blocks until the user
	 * decides (or the screen goes away / 30 minutes pass — then reject, so
	 * a forgotten dialog never wedges the loop forever).
	 */
	private boolean askPlanApproval(String plan) {
		CountDownLatch latch = new CountDownLatch(1);
		planLatch = latch;
		planApproved = false;
		runOnUiThread(() -> {
			TextView planView = new TextView(this);
			planView.setText(plan);
			planView.setTextSize(14f);
			planView.setPadding(dp(16), dp(12), dp(16), dp(12));
			ScrollView planScroll = new ScrollView(this);
			planScroll.addView(planView);
			planDialog = new AlertDialog.Builder(this)
					.setTitle("Plan অনুমোদন করুন?")
					.setView(planScroll)
					.setPositiveButton("Approve — চালান", (dialog, which) -> {
						planApproved = true;
						latch.countDown();
					})
					.setNegativeButton("Reject — বাতিল", (dialog, which) -> {
						planApproved = false;
						latch.countDown();
					})
					.setOnCancelListener(dialog -> {
						planApproved = false;
						latch.countDown();
					})
					.show();
		});
		boolean decided;
		try {
			decided = latch.await(30, TimeUnit.MINUTES);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			decided = false;
		}
		planLatch = null;
		runOnUiThread(() -> {
			if (planDialog != null) {
				planDialog.dismiss();
				planDialog = null;
			}
		});
		boolean approved = decided && planApproved;
		appendLog(approved ? "Plan approved." : "Plan rejected.");
		return approved;
	}

	// -------------------------------------------------------------- helpers

	private TextView sectionLabel(String text) {
		TextView label = new TextView(this);
		label.setText(text);
		label.setTextSize(15f);
		label.setPadding(0, dp(14), 0, dp(4));
		return label;
	}

	private EditText labeledInput(LinearLayout form, String label, String hint) {
		TextView labelView = new TextView(this);
		labelView.setText(label);
		labelView.setTextSize(12f);
		labelView.setPadding(0, dp(8), 0, 0);
		form.addView(labelView);
		EditText input = new EditText(this);
		input.setHint(hint);
		input.setSingleLine(true);
		form.addView(input);
		return input;
	}

	private LinearLayout horizontalRow() {
		LinearLayout row = new LinearLayout(this);
		row.setOrientation(LinearLayout.HORIZONTAL);
		row.setGravity(Gravity.CENTER_VERTICAL);
		return row;
	}

	private Button makeButton(String text, View.OnClickListener listener) {
		Button button = new Button(this);
		button.setText(text);
		button.setOnClickListener(listener);
		return button;
	}

	private void appendLog(String message) {
		runOnUiThread(() -> {
			// Cap log size so a long session does not slow the UI.
			CharSequence text = logView.getText();
			if (text.length() > 20000) {
				logView.setText(text.subSequence(text.length() - 10000, text.length()));
			}
			logView.append(message + "\n");
			logScroll.post(() -> logScroll.fullScroll(ScrollView.FOCUS_DOWN));
		});
	}

	private int dp(int value) {
		return Math.round(value * getResources().getDisplayMetrics().density);
	}
}
