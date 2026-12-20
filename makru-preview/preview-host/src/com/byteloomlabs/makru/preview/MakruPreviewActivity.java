package com.byteloomlabs.makru.preview;

import android.app.Activity;
import android.graphics.Bitmap;
import android.os.Build;
import android.os.Bundle;
import android.window.OnBackInvokedDispatcher;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.byteloomlabs.phoneide.previewhost.LivePreviewView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Makru live preview screen (step 1): opens the bundled sample guest app
 * inside a virtual phone frame, using the same engine proven in step 0.
 * Later steps load the guest APK built from the user's own project and
 * let the AI agent drive this screen through LivePreviewView's tools.
 */
public class MakruPreviewActivity extends Activity {

	private static final String GUEST_ASSET = "guest.apk";
	private static final String GUEST_ENTRY =
			"com.byteloomlabs.phoneide.guest.GuestMainScreen";

	private LivePreviewView preview;
	private TextView logView;
	private ScrollView logScroll;

	@Override
	protected void onCreate(Bundle savedInstanceState) {
		super.onCreate(savedInstanceState);

		LinearLayout root = new LinearLayout(this);
		root.setOrientation(LinearLayout.VERTICAL);

		TextView title = new TextView(this);
		title.setText("Makru Live Preview");
		title.setTextSize(18f);
		title.setPadding(32, 24, 32, 8);
		root.addView(title);

		LinearLayout buttons = new LinearLayout(this);
		buttons.setOrientation(LinearLayout.HORIZONTAL);
		buttons.setGravity(Gravity.CENTER);
		buttons.addView(makeButton("Back", v -> preview.goBack()));
		buttons.addView(makeButton("Screenshot", v -> saveScreenshot()));
		buttons.addView(makeButton("360dp", v -> preview.setVirtualWidthDp(360)));
		buttons.addView(makeButton("320dp", v -> preview.setVirtualWidthDp(320)));
		root.addView(buttons);

		preview = new LivePreviewView(this);
		preview.setCallback(new LivePreviewView.Callback() {
			@Override
			public void onLog(String message) {
				appendLog(message);
			}

			@Override
			public void onError(String where, Throwable error) {
				appendLog("ERROR " + where + ": " + error);
			}
		});
		root.addView(preview, new LinearLayout.LayoutParams(
				ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

		logView = new TextView(this);
		logView.setTextSize(12f);
		logView.setPadding(24, 12, 24, 12);
		logScroll = new ScrollView(this);
		logScroll.addView(logView);
		root.addView(logScroll, new LinearLayout.LayoutParams(
				ViewGroup.LayoutParams.MATCH_PARENT, dp(140)));

		setContentView(root);

		// App opts into predictive back (enableOnBackInvokedCallback), so on
		// Android 13+ onBackPressed() is never called; register explicitly
		// or system Back would finish the preview instead of guest goBack().
		if (Build.VERSION.SDK_INT >= 33) {
			getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
					OnBackInvokedDispatcher.PRIORITY_DEFAULT,
					() -> {
						if (preview == null || !preview.goBack()) {
							finish();
						}
					});
		}

		// Load after layout so the frame has real width/height for density.
		preview.post(this::loadSampleGuest);
	}

	@Override
	public void onBackPressed() {
		if (preview == null || !preview.goBack()) {
			super.onBackPressed();
		}
	}

	private Button makeButton(String text, android.view.View.OnClickListener listener) {
		Button button = new Button(this);
		button.setText(text);
		button.setOnClickListener(listener);
		return button;
	}

	private void loadSampleGuest() {
		try {
			File guest = extractGuestAsset();
			preview.loadGuest(guest, GUEST_ENTRY);
		} catch (Exception e) {
			appendLog("ERROR guest extract fail: " + e);
		}
	}

	private File extractGuestAsset() throws Exception {
		File out = new File(getFilesDir(), GUEST_ASSET);
		try (InputStream in = getAssets().open(GUEST_ASSET);
				OutputStream os = new FileOutputStream(out)) {
			byte[] buf = new byte[8192];
			int n;
			while ((n = in.read(buf)) > 0) {
				os.write(buf, 0, n);
			}
		}
		return out;
	}

	private void saveScreenshot() {
		Bitmap bmp = preview.captureScreenshot();
		if (bmp == null) {
			appendLog("Screenshot fail: frame size 0");
			return;
		}
		try {
			File dir = getExternalFilesDir(android.os.Environment.DIRECTORY_PICTURES);
			if (dir == null) {
				dir = getFilesDir();
			}
			//noinspection ResultOfMethodCallIgnored
			dir.mkdirs();
			File out = new File(dir,
					"makru-preview-" + System.currentTimeMillis() + ".png");
			try (OutputStream os = new FileOutputStream(out)) {
				bmp.compress(Bitmap.CompressFormat.PNG, 100, os);
			}
			appendLog("Screenshot saved: " + out.getAbsolutePath()
					+ " (" + bmp.getWidth() + "x" + bmp.getHeight() + ")");
		} catch (Exception e) {
			appendLog("ERROR screenshot save fail: " + e);
		}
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
