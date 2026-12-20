package com.byteloomlabs.phoneide.previewapi;

import android.content.Context;
import android.content.res.Resources;
import android.view.LayoutInflater;
import android.view.View;

/**
 * Bridge between a guest screen and its host. In the IDE the host is the
 * virtual phone frame; standalone, the guest's own launcher activity hosts.
 */
public abstract class PreviewContext {

	public abstract Context androidContext();

	public Resources resources() {
		return androidContext().getResources();
	}

	public LayoutInflater inflater() {
		return LayoutInflater.from(androidContext());
	}

	public abstract void setContentView(View view);

	public abstract void startScreen(Class<? extends PreviewScreen> screenClass);

	/** Start a screen by class name, resolved in the guest class loader. */
	public abstract void startScreen(String className);

	public abstract void finishScreen();

	/** Send a line to the host log (IDE log panel / AI agent crash feed). */
	public void log(String message) {
	}
}
