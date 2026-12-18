package de.robv.android.xposed;

import java.io.File;
import java.util.Collections;
import java.util.Map;
import java.util.Set;

public final class XSharedPreferences {
    public XSharedPreferences(File prefFile) {}
    public XSharedPreferences(String packageName) {}
    public XSharedPreferences(String packageName, String prefFileName) {}

    public boolean makeWorldReadable() { return false; }
    public File getFile() { return null; }
    public boolean hasFileChanged() { return false; }
    public void reload() {}

    public Map<String, ?> getAll() { return Collections.emptyMap(); }
    public String getString(String key, String defValue) { return defValue; }
    public Set<String> getStringSet(String key, Set<String> defValues) { return defValues; }
    public int getInt(String key, int defValue) { return defValue; }
    public long getLong(String key, long defValue) { return defValue; }
    public float getFloat(String key, float defValue) { return defValue; }
    public boolean getBoolean(String key, boolean defValue) { return defValue; }
    public boolean contains(String key) { return false; }
}
