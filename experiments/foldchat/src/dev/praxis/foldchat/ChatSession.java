package dev.praxis.foldchat;

import android.content.Context;
import android.os.*;
import org.json.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;

final class ChatSession {
    enum State { IDLE, INSTALLING, LOADING, READY, WRITING, UNLOADING }
    static final class Turn {
        final String role;
        String text;
        boolean complete;
        Turn(String role, String text, boolean complete) { this.role=role; this.text=text; this.complete=complete; }
    }
    private static ChatSession instance;
    static synchronized ChatSession get(Context ctx) {
        if (instance == null) instance = new ChatSession(ctx.getApplicationContext());
        return instance;
    }
    final ModelFiles files;
    final Engine engine;
    final ExecutorService inference = Executors.newSingleThreadExecutor();
    final ArrayList<Turn> turns = new ArrayList<>();
    volatile State state = State.IDLE;
    volatile String status;
    volatile long bytes;
    volatile boolean cancelInstall, cancelReply;
    volatile boolean autoLoad;
    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean foreground;
    private final Runnable releaseWhenIdle = new Runnable() {
        @Override public void run() {
            if (foreground) return;
            if (state == State.READY) unload();
            else if (state == State.LOADING || state == State.WRITING) main.postDelayed(this, 5_000);
        }
    };
    void visible(boolean value) {
        foreground=value;
        main.removeCallbacks(releaseWhenIdle);
        if (!value) main.postDelayed(releaseWhenIdle, 30_000);
    }
    private ChatSession(Context app) {
        files = new ModelFiles(new File(app.getNoBackupFilesDir(),"models"));
        engine = new Engine(app,files.shard(0));
        bytes = files.present();
        status = files.ready() ? "Installed • Ready to load" : bytes > 0 ? "Download paused" : "23.4 GB download";
    }
    synchronized boolean beginInstall() {
        if (state != State.IDLE || files.ready()) return false;
        cancelInstall=false; status="Preparing download"; state=State.INSTALLING; return true;
    }
    synchronized void finishInstall(boolean success, String message) {
        status=message; bytes=files.present(); autoLoad=success; state=State.IDLE;
    }
    synchronized void load() {
        if (state!=State.IDLE || !files.ready()) return;
        autoLoad=false;
        status="Loading model from storage…"; state=State.LOADING;
        inference.execute(() -> {
            try { engine.start(); status="Ready • 2,048 token context"; state=State.READY; }
            catch (Exception e) { engine.close(); status=describe(e); state=State.IDLE; }
        });
    }
    synchronized void unload() {
        if (state!=State.READY) return;
        state=State.UNLOADING; status="Unloading model…";
        inference.execute(() -> { engine.close(); status="Installed • Ready to load"; state=State.IDLE; });
    }
    synchronized void checkEngine() {
        if (state==State.READY && !engine.alive()) { engine.close(); state=State.IDLE; status="Android stopped the engine. Close other apps and reload."; }
    }
    synchronized void reset() {
        if (state != State.WRITING) turns.clear();
    }
    synchronized ArrayList<Turn> snapshot() {
        ArrayList<Turn> copy = new ArrayList<>();
        for (Turn t : turns) copy.add(new Turn(t.role,t.text,t.complete));
        return copy;
    }
    synchronized void send(String prompt) {
        if (state!=State.READY || prompt.isEmpty()) return;
        JSONArray messages=new JSONArray();
        try {
            for (Turn t:turns) if (t.complete) messages.put(new JSONObject().put("role",t.role).put("content",t.text));
            messages.put(new JSONObject().put("role","user").put("content",prompt));
        } catch (JSONException e) { status=describe(e); return; }
        Turn user=new Turn("user",prompt,false), assistant=new Turn("assistant","",false);
        turns.add(user); turns.add(assistant);
        cancelReply=false; status="Generating…"; state=State.WRITING;
        inference.execute(() -> {
            long start=SystemClock.elapsedRealtime();
            try {
                int n=engine.reply(messages, piece -> {
                    if (cancelReply) throw new InterruptedIOException("Stopped");
                    synchronized(ChatSession.this) { assistant.text += piece; }
                });
                synchronized(ChatSession.this) {
                    if (assistant.text.isEmpty()) throw new IOException("The model returned an empty reply.");
                    user.complete=true; assistant.complete=true;
                }
                double seconds=Math.max(0.001,(SystemClock.elapsedRealtime()-start)/1000.0);
                status=n>0 ? String.format(Locale.US,"%d tokens • %.1f tok/s including prompt",n,n/seconds) : "Ready";
            } catch (Exception e) {
                status=cancelReply ? "Reply stopped" : describe(e);
                synchronized(ChatSession.this) {
                    if (assistant.text.isEmpty()) turns.remove(assistant);
                }
            } finally {
                if (engine.alive()) state=State.READY;
                else { engine.close(); status="Engine stopped. Close other apps and reload."; state=State.IDLE; }
            }
        });
    }
    void stopReply() { cancelReply=true; engine.interruptReply(); }
    static String describe(Exception e) {
        String s=e.getMessage();
        return s == null || s.isEmpty() ? e.getClass().getSimpleName() : s;
    }
}
