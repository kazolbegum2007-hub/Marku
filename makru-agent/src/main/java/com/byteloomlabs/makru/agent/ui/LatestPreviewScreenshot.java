package com.byteloomlabs.makru.agent.ui;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

/**
 * Bridges the step-1 live preview screenshots into the agent loop.
 *
 * MakruPreviewActivity's Screenshot button saves
 * {@code makru-preview-<millis>.png} into the app-specific external Pictures
 * directory ({@code getExternalFilesDir(DIRECTORY_PICTURES)}). There is no
 * static "last screenshot" API in makru-preview, so this reads the newest
 * such file from that folder.
 *
 * The loop's ScreenshotSource type belongs to the core package and its exact
 * shape is not part of the UI contract, so wiring is reflective and
 * best-effort: if AgentLoop has a one-argument {@code setScreenshotSource}
 * whose parameter is an interface, a dynamic proxy answers its calls from
 * the newest screenshot file (byte[], File, path/base64 String, InputStream,
 * Bitmap or boolean, matching the declared return type). Any mismatch just
 * leaves the loop unwired and reports why — it never breaks a run.
 */
final class LatestPreviewScreenshot {

	private LatestPreviewScreenshot() {
	}

	/** Newest makru-preview-*.png across dirs, or null when there is none. */
	static File findLatest(File... dirs) {
		File latest = null;
		if (dirs != null) {
			for (File dir : dirs) {
				if (dir == null) {
					continue;
				}
				File[] files = dir.listFiles((d, name) ->
						name.startsWith("makru-preview-") && name.endsWith(".png"));
				if (files == null) {
					continue;
				}
				for (File file : files) {
					if (latest == null
							|| file.lastModified() > latest.lastModified()) {
						latest = file;
					}
				}
			}
		}
		return latest;
	}

	/**
	 * Tries to hand the loop a screenshot source backed by the newest
	 * preview screenshot file.
	 *
	 * @return a short status line for the UI log (wired or why not).
	 */
	static String wireIntoLoop(Object agentLoop, File... screenshotDirs) {
		Method setter = null;
		for (Method method : agentLoop.getClass().getMethods()) {
			if (method.getName().equals("setScreenshotSource")
					&& method.getParameterTypes().length == 1) {
				setter = method;
				break;
			}
		}
		if (setter == null) {
			return "Screenshot: loop has no setScreenshotSource, not wired.";
		}
		Class<?> sourceType = setter.getParameterTypes()[0];
		if (!sourceType.isInterface()) {
			return "Screenshot: ScreenshotSource is not an interface ("
					+ sourceType.getName() + "), not wired.";
		}
		InvocationHandler handler = (proxy, method, args) -> {
			String name = method.getName();
			if (name.equals("toString")) {
				return "LatestPreviewScreenshotProxy";
			}
			if (name.equals("hashCode")) {
				return System.identityHashCode(proxy);
			}
			if (name.equals("equals")) {
				return proxy == (args == null ? null : args[0]);
			}
			return answer(method, screenshotDirs);
		};
		try {
			Object source = Proxy.newProxyInstance(
					LatestPreviewScreenshot.class.getClassLoader(),
					new Class<?>[] { sourceType }, handler);
			setter.invoke(agentLoop, source);
		} catch (Exception e) {
			return "Screenshot: wiring fail: " + e;
		}
		File latest = findLatest(screenshotDirs);
		return "Screenshot: wired to latest preview screenshot"
				+ (latest == null
						? " (none saved yet — take one in Makru Live Preview)."
						: ": " + latest.getName());
	}

	private static Object answer(Method method, File... screenshotDirs) throws IOException {
		File latest = findLatest(screenshotDirs);
		Class<?> returnType = method.getReturnType();
		if (returnType == long.class || returnType == Long.class) {
			// lastCaptureMillis(): screenshot timestamp for staleness checks.
			return latest == null ? 0L : latest.lastModified();
		}
		if (returnType == boolean.class || returnType == Boolean.class) {
			return latest != null;
		}
		if (latest == null) {
			return null;
		}
		if (returnType == byte[].class) {
			return readAllBytes(latest);
		}
		if (returnType == File.class) {
			return latest;
		}
		if (returnType == String.class) {
			if (method.getName().toLowerCase().contains("base64")) {
				return Base64.encodeToString(
						readAllBytes(latest), Base64.NO_WRAP);
			}
			return latest.getAbsolutePath();
		}
		if (returnType.isAssignableFrom(FileInputStream.class)) {
			return new FileInputStream(latest);
		}
		if (returnType == Bitmap.class) {
			return BitmapFactory.decodeFile(latest.getAbsolutePath());
		}
		// Unknown return type: PNG bytes are the most likely expectation.
		return readAllBytes(latest);
	}

	private static byte[] readAllBytes(File file) throws IOException {
		try (InputStream in = new FileInputStream(file)) {
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			byte[] buffer = new byte[8192];
			int read;
			while ((read = in.read(buffer)) > 0) {
				out.write(buffer, 0, read);
			}
			return out.toByteArray();
		}
	}
}
