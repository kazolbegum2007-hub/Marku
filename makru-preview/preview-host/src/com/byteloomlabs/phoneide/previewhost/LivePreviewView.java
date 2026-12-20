package com.byteloomlabs.phoneide.previewhost;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.PackageInfo;
import android.content.res.AssetManager;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.util.AttributeSet;
import android.util.DisplayMetrics;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.TextView;

import com.byteloomlabs.phoneide.previewapi.PreviewContext;
import com.byteloomlabs.phoneide.previewapi.PreviewScreen;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Map;

import dalvik.system.DexClassLoader;

/**
 * Virtual phone frame: loads a separate guest APK with DexClassLoader and
 * runs its PreviewScreen screens inside this view's bounds. Proven on
 * vivo I2302 / Android 16 in step 0 (click, typing, scroll, back,
 * screenshot, device preset). No identity faking, no container engine:
 * guest classes/resources come from the guest APK at runtime.
 */
public class LivePreviewView extends FrameLayout {

	public interface Callback {
		void onLog(String message);

		void onError(String where, Throwable error);
	}

	private final Deque<PreviewScreen> stack = new ArrayDeque<>();
	private final Map<PreviewScreen, View> screenViews = new IdentityHashMap<>();
	private Context guestContext;
	private ClassLoader guestLoader;
	private File guestApkFile;
	private String entryClassName;
	private int virtualWidthDp = 360;
	private Callback callback;

	public LivePreviewView(Context context) {
		super(context);
	}

	public LivePreviewView(Context context, AttributeSet attrs) {
		super(context, attrs);
	}

	public void setCallback(Callback callback) {
		this.callback = callback;
	}

	public int getVirtualWidthDp() {
		return virtualWidthDp;
	}

	/** Change virtual device width (dp) and restart the guest. */
	public void setVirtualWidthDp(int widthDp) {
		virtualWidthDp = widthDp;
		log("Device preset: virtual width " + widthDp + "dp, guest restart");
		if (guestApkFile != null) {
			loadGuest(guestApkFile, entryClassName);
		}
	}

	/**
	 * Load (or reload) a guest APK and open its entry screen.
	 * The APK is copied into code cache and made read-only, as Android 14+
	 * requires for dynamically loaded code.
	 */
	public void loadGuest(File apkFile, String entryClass) {
		guestApkFile = apkFile;
		entryClassName = entryClass;
		stack.clear();
		screenViews.clear();
		removeAllViews();
		try {
			File local = copyToCodeCache(apkFile);
			PackageInfo info = getContext().getPackageManager()
					.getPackageArchiveInfo(local.getAbsolutePath(), 0);
			String pkg = info != null ? info.packageName : "unknown";
			String ver = info != null ? info.versionName : "?";
			log("Guest APK: " + pkg + " v" + ver + " (" + local.length() + " bytes)");

			File optDir = new File(getContext().getCodeCacheDir(), "preview-dex");
			//noinspection ResultOfMethodCallIgnored
			optDir.mkdirs();
			guestLoader = new DexClassLoader(local.getAbsolutePath(),
					optDir.getAbsolutePath(), null,
					LivePreviewView.class.getClassLoader());
			guestContext = makeGuestContext(local, guestLoader);

			Class<?> mainCls = guestLoader.loadClass(entryClass);
			log("Guest class loaded: " + mainCls.getName());
			PreviewScreen main = (PreviewScreen) mainCls
					.getDeclaredConstructor().newInstance();
			pushScreen(main);
		} catch (Throwable t) {
			showError("Guest load fail", t);
		}
	}

	public void restartGuest() {
		if (guestApkFile != null) {
			loadGuest(guestApkFile, entryClassName);
		}
	}

	/** Virtual back. Returns false when already at the root screen. */
	public boolean goBack() {
		if (stack.size() <= 1) {
			log("Back: root screen");
			return false;
		}
		PreviewScreen popped = stack.pop();
		popped.onDestroy();
		screenViews.remove(popped);
		PreviewScreen top = stack.peek();
		View cached = screenViews.get(top);
		if (cached != null) {
			showView(cached);
		} else {
			top.onCreate();
		}
		log("Back: " + top.getClass().getSimpleName() + " (stack " + stack.size() + ")");
		return true;
	}

	public int stackDepth() {
		return stack.size();
	}

	/** Render the frame to a bitmap, for the user and for AI UI checks. */
	public Bitmap captureScreenshot() {
		int w = getWidth();
		int h = getHeight();
		if (w <= 0 || h <= 0) {
			return null;
		}
		Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
		draw(new Canvas(bmp));
		return bmp;
	}

	private File copyToCodeCache(File source) throws Exception {
		File dir = new File(getContext().getCodeCacheDir(), "preview-guest");
		//noinspection ResultOfMethodCallIgnored
		dir.mkdirs();
		File out = new File(dir, "guest.apk");
		if (out.exists()) {
			//noinspection ResultOfMethodCallIgnored
			out.setWritable(true);
			//noinspection ResultOfMethodCallIgnored
			out.delete();
		}
		try (InputStream in = new FileInputStream(source);
				OutputStream os = new FileOutputStream(out)) {
			byte[] buf = new byte[8192];
			int n;
			while ((n = in.read(buf)) > 0) {
				os.write(buf, 0, n);
			}
		}
		//noinspection ResultOfMethodCallIgnored
		out.setReadOnly();
		return out;
	}

	private Context makeGuestContext(File guestApk, ClassLoader loader) throws Exception {
		AssetManager assets = AssetManager.class.getDeclaredConstructor().newInstance();
		Method addAssetPath = AssetManager.class.getMethod("addAssetPath", String.class);
		addAssetPath.invoke(assets, guestApk.getAbsolutePath());

		int frameW = Math.max(getWidth(), 1);
		int frameH = Math.max(getHeight(), 1);
		float density = (float) frameW / virtualWidthDp;
		DisplayMetrics metrics = new DisplayMetrics();
		metrics.widthPixels = frameW;
		metrics.heightPixels = frameH;
		metrics.density = density;
		metrics.scaledDensity = density;
		metrics.densityDpi = Math.round(density * 160f);
		metrics.xdpi = metrics.densityDpi;
		metrics.ydpi = metrics.densityDpi;

		Configuration config = new Configuration(getResources().getConfiguration());
		config.screenWidthDp = virtualWidthDp;
		config.screenHeightDp = Math.round(virtualWidthDp * (float) frameH / frameW);
		config.smallestScreenWidthDp = virtualWidthDp;
		config.densityDpi = metrics.densityDpi;
		config.orientation = Configuration.ORIENTATION_PORTRAIT;
		config.fontScale = 1.0f;

		final Resources guestRes = new Resources(assets, metrics, config);
		final Resources.Theme theme = guestRes.newTheme();
		theme.applyStyle(android.R.style.Theme_Material_Light_NoActionBar, true);
		log("Virtual device: " + virtualWidthDp + "x" + config.screenHeightDp
				+ "dp, density " + String.format("%.2f", density));

		final Context base = getContext();
		return new ContextWrapper(base) {
			@Override
			public Resources getResources() {
				return guestRes;
			}

			@Override
			public AssetManager getAssets() {
				return assets;
			}

			@Override
			public ClassLoader getClassLoader() {
				return loader;
			}

			@Override
			public Resources.Theme getTheme() {
				return theme;
			}
		};
	}

	private PreviewContext makeContextFor(final PreviewScreen screen) {
		return new PreviewContext() {
			@Override
			public Context androidContext() {
				return guestContext;
			}

			@Override
			public LayoutInflater inflater() {
				return LayoutInflater.from(getContext()).cloneInContext(guestContext);
			}

			@Override
			public void setContentView(View view) {
				screenViews.put(screen, view);
				showView(view);
			}

			@Override
			public void startScreen(Class<? extends PreviewScreen> cls) {
				try {
					pushScreen(cls.getDeclaredConstructor().newInstance());
				} catch (Throwable t) {
					showError("startScreen fail", t);
				}
			}

			@Override
			public void startScreen(String className) {
				try {
					Class<?> cls = guestLoader.loadClass(className);
					pushScreen((PreviewScreen) cls.getDeclaredConstructor().newInstance());
				} catch (Throwable t) {
					showError("startScreen fail", t);
				}
			}

			@Override
			public void finishScreen() {
				goBack();
			}

			@Override
			public void log(String message) {
				LivePreviewView.this.log(message);
			}
		};
	}

	private void pushScreen(PreviewScreen screen) {
		stack.push(screen);
		screen.attach(makeContextFor(screen));
		try {
			screen.onCreate();
			log("Screen: " + screen.getClass().getSimpleName()
					+ " (stack " + stack.size() + ")");
		} catch (Throwable t) {
			showError("Screen onCreate fail", t);
		}
	}

	private void showView(View view) {
		removeAllViews();
		addView(view, new LayoutParams(LayoutParams.MATCH_PARENT,
				LayoutParams.MATCH_PARENT));
	}

	private void log(String message) {
		if (callback != null) {
			callback.onLog(message);
		}
	}

	private void showError(String where, Throwable t) {
		log("ERROR " + where + ": " + t);
		if (callback != null) {
			callback.onError(where, t);
		}
		TextView err = new TextView(getContext());
		err.setText(where + "\n" + t);
		err.setTextColor(0xFFB71C1C);
		err.setPadding(32, 32, 32, 32);
		showView(err);
	}
}
