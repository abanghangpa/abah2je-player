package com.tonton.player;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    private static final int REQ_SOURCE = 1;
    private static final int POS_FAV = 0;
    private static final int POS_ALL = 1;

    private ListView groupList, channelList;
    private EditText search;
    private TextView sourceTitle, status;
    private ProgressBar progress;

    private final ExecutorService exec = Executors.newSingleThreadExecutor();
    private Source source;
    private String loadedSourceId;
    private int loadToken;

    private List<Channel> all = new ArrayList<>();
    private final Map<String, List<Channel>> byGroup = new LinkedHashMap<>();
    private final List<String> groupNames = new ArrayList<>();
    private Set<String> favs;
    private int groupPos = POS_ALL;

    private final GroupAdapter groupAdapter = new GroupAdapter();
    private final ChannelAdapter channelAdapter = new ChannelAdapter();
    private List<Channel> shown = new ArrayList<>();
    private List<Channel> lastQueue;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        groupList = findViewById(R.id.groups);
        channelList = findViewById(R.id.channels);
        search = findViewById(R.id.search);
        sourceTitle = findViewById(R.id.sourceTitle);
        status = findViewById(R.id.status);
        progress = findViewById(R.id.progress);

        favs = Store.favourites(this);
        groupList.setAdapter(groupAdapter);
        channelList.setAdapter(channelAdapter);

        groupList.setOnItemClickListener((p, v, pos, id) -> {
            selectGroup(pos);
            channelList.requestFocus();
        });
        groupList.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                if (groupList.hasFocus() && pos != groupPos) selectGroup(pos);
            }

            @Override
            public void onNothingSelected(AdapterView<?> p) {}
        });
        channelList.setOnItemClickListener((p, v, pos, id) -> play(pos));
        channelList.setOnItemLongClickListener((p, v, pos, id) -> {
            toggleFavourite(pos);
            return true;
        });

        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) { applyFilter(); }
        });

        findViewById(R.id.refresh).setOnClickListener(v -> {
            if (source != null) load(true);
        });
        findViewById(R.id.sources).setOnClickListener(v -> showPlaylists());
        sourceTitle.setOnClickListener(v -> showPlaylists());

        source = Store.current(this);
        if (source == null) {
            showEmpty();
            if (savedInstanceState == null) openSourceEditor(null);
        } else {
            load(false);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        favs = Store.favourites(this);
        channelAdapter.notifyDataSetChanged();
        groupAdapter.notifyDataSetChanged();
        // Return to the channel last watched in the player
        if (lastQueue != null && PlaybackQueue.list == lastQueue && lastQueue == shown
                && PlaybackQueue.index < shown.size()) {
            channelList.setSelection(PlaybackQueue.index);
            channelList.requestFocus();
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        exec.shutdownNow();
    }

    // ---------- loading ----------

    private void showEmpty() {
        sourceTitle.setText(R.string.app_name);
        all = new ArrayList<>();
        rebuildGroups();
        status.setText("No playlist yet. Tap Playlists to add your M3U link or Xtream login.");
    }

    private void load(final boolean refresh) {
        final Source s = source;
        final int token = ++loadToken;
        sourceTitle.setText(s.name.isEmpty() ? getString(R.string.app_name) : s.name);
        progress.setVisibility(View.VISIBLE);
        status.setText(refresh ? "Downloading playlist…" : "Loading…");
        exec.execute(() -> {
            try {
                final List<Channel> list = ChannelLoader.load(getApplicationContext(), s, refresh);
                runOnUiThread(() -> {
                    if (isFinishing() || token != loadToken) return;
                    progress.setVisibility(View.GONE);
                    boolean newSource = !s.id.equals(loadedSourceId);
                    loadedSourceId = s.id;
                    setChannels(list, newSource);
                });
            } catch (final Throwable e) {
                runOnUiThread(() -> {
                    if (isFinishing() || token != loadToken) return;
                    progress.setVisibility(View.GONE);
                    String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                    status.setText("Couldn't load playlist: " + msg);
                    if (!s.id.equals(loadedSourceId)) {
                        loadedSourceId = s.id;
                        all = new ArrayList<>();
                        rebuildGroups();
                    }
                });
            }
        });
    }

    private void setChannels(List<Channel> list, boolean newSource) {
        all = list;
        if (newSource) {
            groupPos = hasFavourites() ? POS_FAV : POS_ALL;
            search.setText("");
        }
        rebuildGroups();
        status.setText(String.format(Locale.US, "%,d channels · %d groups · long-press a channel to favourite",
                all.size(), byGroup.size()));
        if (newSource) channelList.requestFocus();
    }

    private void rebuildGroups() {
        byGroup.clear();
        for (Channel c : all) {
            List<Channel> g = byGroup.get(c.group);
            if (g == null) {
                g = new ArrayList<>();
                byGroup.put(c.group, g);
            }
            g.add(c);
        }
        groupNames.clear();
        groupNames.add("★ Favourites");
        groupNames.add("All channels");
        groupNames.addAll(byGroup.keySet());
        if (groupPos >= groupNames.size()) groupPos = POS_ALL;
        groupAdapter.notifyDataSetChanged();
        groupList.setItemChecked(groupPos, true);
        applyFilter();
    }

    // ---------- filtering ----------

    private boolean isFav(Channel c) {
        return source != null && favs.contains(Store.favKey(source, c));
    }

    private boolean hasFavourites() {
        for (Channel c : all) if (isFav(c)) return true;
        return false;
    }

    private int countFavourites() {
        int n = 0;
        for (Channel c : all) if (isFav(c)) n++;
        return n;
    }

    private void selectGroup(int pos) {
        groupPos = pos;
        groupList.setItemChecked(pos, true);
        applyFilter();
        channelList.setSelection(0);
    }

    private List<Channel> baseList() {
        if (groupPos == POS_ALL) return all;
        if (groupPos == POS_FAV) {
            List<Channel> out = new ArrayList<>();
            for (Channel c : all) if (isFav(c)) out.add(c);
            return out;
        }
        List<Channel> g = byGroup.get(groupNames.get(groupPos));
        return g != null ? g : new ArrayList<>();
    }

    private void applyFilter() {
        String q = search.getText().toString().trim().toLowerCase(Locale.ROOT);
        if (q.isEmpty()) {
            shown = baseList();
        } else {
            // Search looks through every channel, not just the open group
            List<Channel> out = new ArrayList<>();
            for (Channel c : all) if (c.name.toLowerCase(Locale.ROOT).contains(q)) out.add(c);
            shown = out;
        }
        channelAdapter.notifyDataSetChanged();
    }

    // ---------- actions ----------

    private void play(int pos) {
        if (pos < 0 || pos >= shown.size()) return;
        PlaybackQueue.list = shown;
        PlaybackQueue.index = pos;
        PlaybackQueue.sourceUserAgent = source != null ? source.userAgent : null;
        lastQueue = shown;
        startActivity(new Intent(this, PlayerActivity.class));
    }

    private void toggleFavourite(int pos) {
        if (source == null || pos < 0 || pos >= shown.size()) return;
        Channel c = shown.get(pos);
        boolean now = Store.toggleFavourite(this, Store.favKey(source, c));
        favs = Store.favourites(this);
        Toast.makeText(this, (now ? "Added to favourites: " : "Removed from favourites: ") + c.name,
                Toast.LENGTH_SHORT).show();
        if (groupPos == POS_FAV && search.getText().length() == 0) {
            applyFilter();
        } else {
            channelAdapter.notifyDataSetChanged();
        }
        groupAdapter.notifyDataSetChanged();
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_MENU && channelList.hasFocus()) {
            toggleFavourite(channelList.getSelectedItemPosition());
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    private void showPlaylists() {
        final List<Source> list = Store.sources(this);
        String[] items = new String[list.size() + 1];
        for (int i = 0; i < list.size(); i++) {
            Source s = list.get(i);
            String mark = source != null && s.id.equals(source.id) ? "● " : "   ";
            items[i] = mark + (s.name.isEmpty() ? "Playlist " + (i + 1) : s.name);
        }
        items[list.size()] = "+ Add playlist";
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle("Playlists")
                .setItems(items, (d, which) -> {
                    if (which == list.size()) {
                        openSourceEditor(null);
                    } else {
                        source = list.get(which);
                        Store.setCurrent(this, source.id);
                        load(false);
                    }
                });
        if (source != null) {
            b.setNeutralButton("Edit current", (d, w) -> openSourceEditor(source.id));
        }
        b.setNegativeButton("Close", null).show();
    }

    private void openSourceEditor(String id) {
        Intent i = new Intent(this, SourceActivity.class);
        if (id != null) i.putExtra(SourceActivity.EXTRA_ID, id);
        startActivityForResult(i, REQ_SOURCE);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_SOURCE || resultCode != RESULT_OK) return;
        source = Store.current(this);
        loadedSourceId = null;
        if (source == null) showEmpty();
        else load(true);
    }

    // ---------- adapters ----------

    private class GroupAdapter extends BaseAdapter {
        @Override public int getCount() { return groupNames.size(); }
        @Override public Object getItem(int p) { return groupNames.get(p); }
        @Override public long getItemId(int p) { return p; }

        @Override
        public View getView(int pos, View convertView, ViewGroup parent) {
            TextView tv = (TextView) (convertView != null ? convertView
                    : LayoutInflater.from(MainActivity.this).inflate(R.layout.item_group, parent, false));
            int count;
            if (pos == POS_FAV) count = countFavourites();
            else if (pos == POS_ALL) count = all.size();
            else {
                List<Channel> g = byGroup.get(groupNames.get(pos));
                count = g != null ? g.size() : 0;
            }
            tv.setText(groupNames.get(pos) + "  (" + count + ")");
            return tv;
        }
    }

    private static class Holder {
        TextView num, name, star;
        ImageView logo;
    }

    private class ChannelAdapter extends BaseAdapter {
        @Override public int getCount() { return shown.size(); }
        @Override public Object getItem(int p) { return shown.get(p); }
        @Override public long getItemId(int p) { return p; }

        @Override
        public View getView(int pos, View convertView, ViewGroup parent) {
            View v = convertView;
            Holder h;
            if (v == null) {
                v = LayoutInflater.from(MainActivity.this).inflate(R.layout.item_channel, parent, false);
                h = new Holder();
                h.num = v.findViewById(R.id.num);
                h.name = v.findViewById(R.id.name);
                h.star = v.findViewById(R.id.star);
                h.logo = v.findViewById(R.id.logo);
                v.setTag(h);
            } else {
                h = (Holder) v.getTag();
            }
            Channel c = shown.get(pos);
            h.num.setText(String.valueOf(pos + 1));
            h.name.setText(c.name);
            h.star.setVisibility(isFav(c) ? View.VISIBLE : View.GONE);
            LogoLoader.load(c.logo, h.logo);
            return v;
        }
    }
}
