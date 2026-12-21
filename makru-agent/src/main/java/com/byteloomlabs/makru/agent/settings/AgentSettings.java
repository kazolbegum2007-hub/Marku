package com.byteloomlabs.makru.agent.settings;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyPermanentlyInvalidatedException;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Makru AI agent settings (step 2).
 *
 * Non-secret fields (provider type, cost limit, last project) live in
 * plain SharedPreferences. Base URL, model and API key are stored PER
 * PROVIDER TYPE (base_url_<type>, model_<type>, api_key_encrypted_<type>)
 * so switching provider never clobbers another provider's settings; the
 * pre-fix single keys are read once as a fallback for the provider that
 * was selected when they were written. The API key is encrypted with
 * an AES/GCM key generated inside the Android Keystore, so the key material
 * never leaves the device and the stored value is useless if the prefs file
 * is copied elsewhere. Implemented directly on the platform Keystore API —
 * no androidx.security dependency needed.
 *
 * Stored API-key format: Base64(iv) + ":" + Base64(ciphertext), NO_WRAP.
 */
public final class AgentSettings {

	public static final long DEFAULT_COST_LIMIT_TOKENS = 100_000L;

	private static final String PREFS_NAME = "makru_agent_settings";
	private static final String KEY_PROVIDER_TYPE = "provider_type";
	private static final String KEY_BASE_URL = "base_url";
	private static final String KEY_MODEL = "model";
	// Per-provider keys are KEY_BASE_URL + "_" + type etc.
	private static final String KEY_COST_LIMIT = "cost_limit_tokens";
	private static final String KEY_PROJECT_PATH = "project_path";
	private static final String KEY_API_KEY_ENCRYPTED = "api_key_encrypted";

	private static final String KEYSTORE_ALIAS = "makru_agent_api_key";
	private static final String TRANSFORMATION = "AES/GCM/NoPadding";
	private static final int GCM_TAG_BITS = 128;

	private final SharedPreferences prefs;

	public AgentSettings(Context context) {
		prefs = context.getApplicationContext()
				.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
	}

	public String getProviderType() {
		return prefs.getString(KEY_PROVIDER_TYPE, "");
	}

	public String getBaseUrl() {
		return getBaseUrl(getProviderType());
	}

	public String getBaseUrl(String type) {
		return perProvider(KEY_BASE_URL, type);
	}

	public String getModel() {
		return getModel(getProviderType());
	}

	public String getModel(String type) {
		return perProvider(KEY_MODEL, type);
	}

	private String perProvider(String baseKey, String type) {
		String t = normalizeType(type);
		if (!t.isEmpty() && prefs.contains(baseKey + "_" + t)) {
			return prefs.getString(baseKey + "_" + t, "");
		}
		// Legacy single-value fallback: only for the provider that was
		// selected when the legacy value was written.
		if (t.equals(normalizeType(getProviderType()))) {
			return prefs.getString(baseKey, "");
		}
		return "";
	}

	private static String normalizeType(String type) {
		return type == null ? "" : type.trim().toLowerCase(java.util.Locale.US);
	}

	public long getCostLimitTokens() {
		return prefs.getLong(KEY_COST_LIMIT, DEFAULT_COST_LIMIT_TOKENS);
	}

	public String getProjectPath() {
		return prefs.getString(KEY_PROJECT_PATH, "");
	}

	public void setProjectPath(String path) {
		prefs.edit().putString(KEY_PROJECT_PATH, path == null ? "" : path).apply();
	}

	/** True when an encrypted API key is stored (even if it cannot be read). */
	public boolean hasStoredApiKey() {
		return hasStoredApiKey(getProviderType());
	}

	public boolean hasStoredApiKey(String type) {
		String stored = storedApiKeyCiphertext(type);
		return stored != null && !stored.isEmpty();
	}

	private String storedApiKeyCiphertext(String type) {
		String t = normalizeType(type);
		if (!t.isEmpty() && prefs.contains(KEY_API_KEY_ENCRYPTED + "_" + t)) {
			return prefs.getString(KEY_API_KEY_ENCRYPTED + "_" + t, "");
		}
		if (t.equals(normalizeType(getProviderType()))) {
			return prefs.getString(KEY_API_KEY_ENCRYPTED, "");
		}
		return "";
	}

	/**
	 * Decrypted API key, or "" when none is stored or decryption fails
	 * (for example the Keystore key was invalidated). Callers can tell the
	 * two apart with {@link #hasStoredApiKey()}.
	 */
	public String getApiKey() {
		return getApiKey(getProviderType());
	}

	public String getApiKey(String type) {
		String stored = storedApiKeyCiphertext(type);
		if (stored == null || stored.isEmpty()) {
			return "";
		}
		try {
			int split = stored.indexOf(':');
			if (split <= 0) {
				return "";
			}
			byte[] iv = Base64.decode(stored.substring(0, split), Base64.NO_WRAP);
			byte[] ciphertext = Base64.decode(stored.substring(split + 1), Base64.NO_WRAP);
			Cipher cipher = Cipher.getInstance(TRANSFORMATION);
			cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(),
					new GCMParameterSpec(GCM_TAG_BITS, iv));
			return new String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8);
		} catch (KeyPermanentlyInvalidatedException e) {
			// Keystore key is dead (e.g. lock-screen change): delete it and
			// regenerate so the NEXT save works. The stored ciphertext is
			// left untouched; the user must re-enter the key.
			try {
				deleteKey();
				getOrCreateKey();
			} catch (Exception ignored) {
				// Next encrypt attempt will surface the real error.
			}
			return "";
		} catch (Exception e) {
			// Decrypt failure never deletes the ciphertext: it may succeed
			// later, and destroying it would lose the key for good.
			return "";
		}
	}

	/**
	 * Saves all settings for one provider type in one atomic edit. An empty
	 * apiKey clears that provider's stored key. If encryption fails NOTHING
	 * is saved (no half-updated settings).
	 *
	 * @return null on success, or an error message.
	 */
	public String save(String providerType, String baseUrl, String model,
			String apiKey, long costLimitTokens) {
		String type = normalizeType(providerType);
		String encrypted = null;
		if (apiKey != null && !apiKey.isEmpty()) {
			try {
				encrypted = encrypt(apiKey);
			} catch (Exception e) {
				return "API key encrypt fail (nothing saved): " + e;
			}
		}
		SharedPreferences.Editor editor = prefs.edit()
				.putString(KEY_PROVIDER_TYPE, nullToEmpty(providerType))
				.putLong(KEY_COST_LIMIT,
						costLimitTokens > 0 ? costLimitTokens : DEFAULT_COST_LIMIT_TOKENS);
		if (!type.isEmpty()) {
			editor.putString(KEY_BASE_URL + "_" + type, nullToEmpty(baseUrl));
			editor.putString(KEY_MODEL + "_" + type, nullToEmpty(model));
			if (encrypted == null) {
				editor.remove(KEY_API_KEY_ENCRYPTED + "_" + type);
			} else {
				editor.putString(KEY_API_KEY_ENCRYPTED + "_" + type, encrypted);
			}
		}
		// commit(), not apply(): the encrypted key must be on disk before
		// we tell the user it is saved.
		if (!editor.commit()) {
			return "Settings save fail: SharedPreferences commit returned false";
		}
		return null;
	}

	private String encrypt(String plainText) throws Exception {
		Cipher cipher = Cipher.getInstance(TRANSFORMATION);
		try {
			cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey());
		} catch (KeyPermanentlyInvalidatedException e) {
			deleteKey();
			cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey());
		}
		byte[] iv = cipher.getIV();
		byte[] ciphertext = cipher.doFinal(plainText.getBytes(StandardCharsets.UTF_8));
		return Base64.encodeToString(iv, Base64.NO_WRAP) + ":"
				+ Base64.encodeToString(ciphertext, Base64.NO_WRAP);
	}

	private void deleteKey() throws Exception {
		KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
		keyStore.load(null);
		if (keyStore.containsAlias(KEYSTORE_ALIAS)) {
			keyStore.deleteEntry(KEYSTORE_ALIAS);
		}
	}

	private SecretKey getOrCreateKey() throws Exception {
		KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
		keyStore.load(null);
		if (keyStore.containsAlias(KEYSTORE_ALIAS)) {
			KeyStore.Entry entry = keyStore.getEntry(KEYSTORE_ALIAS, null);
			if (entry instanceof KeyStore.SecretKeyEntry) {
				return ((KeyStore.SecretKeyEntry) entry).getSecretKey();
			}
		}
		KeyGenerator generator = KeyGenerator.getInstance(
				KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
		generator.init(new KeyGenParameterSpec.Builder(KEYSTORE_ALIAS,
				KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
				.setBlockModes(KeyProperties.BLOCK_MODE_GCM)
				.setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
				.build());
		return generator.generateKey();
	}

	private static String nullToEmpty(String value) {
		return value == null ? "" : value;
	}
}
