package com.byteloomlabs.phoneide.previewapi;

import android.content.Context;
import android.view.View;

/**
 * One screen of a guest app. Guest code subclasses this instead of
 * android.app.Activity so the same guest APK runs inside the IDE virtual
 * frame and standalone through a wrapper launcher activity.
 */
public abstract class PreviewScreen {

	private PreviewContext ctx;

	public final void attach(PreviewContext ctx) {
		this.ctx = ctx;
	}

	public final PreviewContext previewContext() {
		return ctx;
	}

	public final Context androidContext() {
		return ctx.androidContext();
	}

	public final void setContentView(View view) {
		ctx.setContentView(view);
	}

	public final void startScreen(Class<? extends PreviewScreen> screenClass) {
		ctx.startScreen(screenClass);
	}

	public final void startScreen(String className) {
		ctx.startScreen(className);
	}

	public final void finish() {
		ctx.finishScreen();
	}

	public final void log(String message) {
		ctx.log(message);
	}

	public void onCreate() {
	}

	public void onDestroy() {
	}
}
