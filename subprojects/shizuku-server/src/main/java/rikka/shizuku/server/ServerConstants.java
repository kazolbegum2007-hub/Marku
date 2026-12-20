package rikka.shizuku.server;

import com.itsaky.androidide.buildinfo.BuildInfo;

public class ServerConstants {

	public static final int MANAGER_APP_NOT_FOUND = 50;

	// Makru: real applicationId; permission/action strings below must keep matching
	// the manifest literals, so they stay on the upstream package prefix.
	public static final String MANAGER_APPLICATION_ID = "com.byteloomlabs.makru";
	public static final String PERMISSION = BuildInfo.PACKAGE_NAME + ".shizuku.permission.SHIZUKU_API_V23";
	public static final String REQUEST_PERMISSION_ACTION = BuildInfo.PACKAGE_NAME + ".shizuku.intent.action.REQUEST_PERMISSION";

}
