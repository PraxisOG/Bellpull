package dev.praxis.foldchat;

import android.app.*;
import android.content.*;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.*;
import android.view.*;
import android.widget.*;
import java.util.*;

public final class ChatActivity extends Activity {
    private static final int BG=0xfff6f7f3, INK=0xff172c26, GREEN=0xff165846, SUB=0xff50655c, LINE=0xffd5ded6;
    private ChatSession session;
    private final Handler ui=new Handler(Looper.getMainLooper());
    private LinearLayout panel, transcript, composer;
    private ScrollView scroll;
    private TextView status, header;
    private EditText input;
    private Button action, send, clear;
    private ProgressBar progress;
    private final ArrayList<TextView> bubbles=new ArrayList<>();
    private final Runnable tick=new Runnable(){ public void run(){ render(); ui.postDelayed(this,240); } };
    private int dp(int n){ return Math.round(getResources().getDisplayMetrics().density*n); }
    private GradientDrawable surface(int color,int radius,int stroke){
        GradientDrawable g=new GradientDrawable(); g.setColor(color); g.setCornerRadius(dp(radius));
        if(stroke!=0) g.setStroke(dp(1),stroke); return g;
    }
    private TextView label(String text,int size,int color) {
        TextView v=new TextView(this); v.setText(text); v.setTextSize(size); v.setTextColor(color); return v;
    }
    private Button button(String name,boolean primary){
        Button b=new Button(this); b.setText(name); b.setAllCaps(false); b.setTextSize(15);
        b.setTextColor(primary?Color.WHITE:GREEN); b.setBackground(surface(primary?GREEN:BG,12,primary?0:LINE));
        b.setMinHeight(dp(44)); b.setMinimumHeight(dp(44)); b.setMinWidth(dp(64)); b.setMinimumWidth(dp(64));
        b.setPadding(dp(15),0,dp(15),0); return b;
    }
    @Override public void onCreate(Bundle saved){
        super.onCreate(saved); session=ChatSession.get(this);
        getWindow().setDecorFitsSystemWindows(false);
        getWindow().setStatusBarColor(Color.TRANSPARENT); getWindow().setNavigationBarColor(Color.TRANSPARENT);
        FrameLayout root=new FrameLayout(this); root.setBackgroundColor(BG);
        panel=new LinearLayout(this); panel.setOrientation(LinearLayout.VERTICAL); panel.setPadding(dp(18),dp(14),dp(18),dp(10));
        root.addView(panel,new FrameLayout.LayoutParams(-1,-1,Gravity.CENTER_HORIZONTAL));
        root.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->{
            int w=Math.min(r-l,dp(760));
            if(w>0 && panel.getLayoutParams().width!=w){ FrameLayout.LayoutParams lp=(FrameLayout.LayoutParams)panel.getLayoutParams(); lp.width=w; panel.setLayoutParams(lp); }
        });
        root.setOnApplyWindowInsetsListener((v,insets)->{
            android.graphics.Insets bars=insets.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout()|WindowInsets.Type.ime());
            v.setPadding(bars.left,bars.top,bars.right,bars.bottom); return insets;
        });
        LinearLayout head=new LinearLayout(this); head.setGravity(Gravity.CENTER_VERTICAL);
        header=label("FoldChat",28,INK); header.setTypeface(Typeface.create("sans-serif-medium",Typeface.NORMAL));
        head.addView(header,new LinearLayout.LayoutParams(0,-2,1)); clear=button("New chat",false); head.addView(clear); panel.addView(head);
        clear.setOnClickListener(v->{session.reset(); render();});
        TextView model=label("Qwen4-35B-A3B  ·  IQ2_XXS",15,SUB);
        model.setPadding(0,dp(5),0,dp(14)); panel.addView(model);
        LinearLayout controls=new LinearLayout(this); controls.setGravity(Gravity.CENTER_VERTICAL); controls.setPadding(dp(12),dp(8),dp(8),dp(8));
        controls.setBackground(surface(0xffe9efe9,14,0));
        status=label("",14,INK); status.setPadding(0,0,dp(8),0); controls.addView(status,new LinearLayout.LayoutParams(0,-2,1));
        action=button("Install",false); controls.addView(action); panel.addView(controls);
        progress=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal); progress.setMax(1000);
        progress.setProgressTintList(ColorStateList.valueOf(GREEN)); panel.addView(progress,new LinearLayout.LayoutParams(-1,dp(6)));
        action.setOnClickListener(v -> handleAction());
        scroll=new ScrollView(this); scroll.setFillViewport(false);
        transcript=new LinearLayout(this); transcript.setOrientation(LinearLayout.VERTICAL); transcript.setPadding(0,dp(6),0,dp(8));
        scroll.addView(transcript); panel.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        composer=new LinearLayout(this); composer.setGravity(Gravity.BOTTOM);
        input=new EditText(this); input.setTextSize(16); input.setTextColor(INK); input.setHintTextColor(SUB);
        input.setBackground(surface(Color.WHITE,14,LINE)); input.setHint("Message Qwen"); input.setPadding(dp(12),dp(10),dp(12),dp(10));
        input.setMinLines(1); input.setMaxLines(4); input.setInputType(android.text.InputType.TYPE_CLASS_TEXT|
            android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE|android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        if(saved!=null) input.setText(saved.getString("draft",""));
        LinearLayout.LayoutParams ip=new LinearLayout.LayoutParams(0,-2,1); ip.rightMargin=dp(8); composer.addView(input,ip);
        send=button("Send",true); composer.addView(send); panel.addView(composer);
        send.setOnClickListener(v->{ if(session.state==ChatSession.State.WRITING) session.stopReply();
            else if(session.state==ChatSession.State.READY) { String text=input.getText().toString().trim(); if(!text.isEmpty()){session.send(text); input.setText("");} }
            render();
        });
        root.setFocusableInTouchMode(true); setContentView(root);
        WindowInsetsController wc=getWindow().getInsetsController(); if(wc!=null) wc.setSystemBarsAppearance(
            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS|WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS|WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
    }
    private void handleAction(){
        switch(session.state){
            case IDLE:
                if(session.files.ready()) session.load();
                else if(session.beginInstall()) {
                    try {
                        startForegroundService(new Intent(this,InstallService.class));
                        if (Build.VERSION.SDK_INT>=33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                                != android.content.pm.PackageManager.PERMISSION_GRANTED && !getPreferences(0).getBoolean("asked",false)) {
                            getPreferences(0).edit().putBoolean("asked",true).apply();
                            requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS},14);
                        }
                    }
                    catch(RuntimeException e){ session.finishInstall(false,ChatSession.describe(e)); }
                }
                break;
            case INSTALLING: session.cancelInstall=true; break;
            case READY: session.unload(); break;
            default: break;
        }
        render();
    }
    private void render(){
        if(session.autoLoad && session.state==ChatSession.State.IDLE) session.load();
        session.checkEngine();
        ChatSession.State state=session.state;
        boolean busy=state==ChatSession.State.WRITING, downloading=state==ChatSession.State.INSTALLING;
        boolean ready=state==ChatSession.State.READY;
        String s=session.status;
        status.setText(downloading ? (session.cancelInstall?"Pausing…":s+"\n"+String.format(Locale.US,"%.2f / 23.40 GB",session.bytes/1e9)) : s);
        progress.setVisibility(downloading || state==ChatSession.State.LOADING ? View.VISIBLE : View.GONE);
        progress.setIndeterminate(state==ChatSession.State.LOADING);
        if(downloading) progress.setProgress((int)(1000L*session.bytes/ModelFiles.TOTAL));
        boolean installed=session.files.ready();
        action.setText(downloading?"Pause":ready?"Unload":installed?"Load":session.bytes>0?"Resume":"Install");
        action.setVisibility(ready||state==ChatSession.State.IDLE||downloading ? View.VISIBLE : View.GONE);
        action.setEnabled(!downloading||!session.cancelInstall);
        send.setText(busy?"Stop":"Send"); send.setEnabled(ready||busy); send.setAlpha(send.isEnabled()?1f:.45f);
        input.setEnabled(ready||busy);
        ArrayList<ChatSession.Turn> all=session.snapshot();
        clear.setVisibility(all.isEmpty()?View.GONE:View.VISIBLE); clear.setEnabled(!busy);
        if(bubbles.size()>all.size()){ bubbles.clear(); transcript.removeAllViews(); }
        boolean follow=!scroll.canScrollVertically(1),changed=false;
        for(int i=0;i<all.size();i++){
            ChatSession.Turn turn=all.get(i); boolean user="user".equals(turn.role);
            if(i>=bubbles.size()){
                TextView v=label("",17,INK); v.setTextIsSelectable(true); v.setPadding(dp(14),dp(10),dp(14),dp(10));
                v.setBackground(surface(user?0xffd8ecdf:Color.WHITE,14,user?0:LINE));
                LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-2,-2);
                lp.gravity=user?Gravity.END:Gravity.START; lp.topMargin=dp(8); if(user)lp.leftMargin=dp(24);else lp.rightMargin=dp(16);
                transcript.addView(v,lp); bubbles.add(v); changed=true;
            }
            TextView v=bubbles.get(i);
            String line=turn.text.isEmpty()?"…":turn.text;
            if(!line.contentEquals(v.getText())) { v.setText(line); changed=true; }
        }
        if(changed && follow) scroll.post(()->scroll.fullScroll(View.FOCUS_DOWN));
    }
    @Override protected void onResume(){super.onResume(); session.visible(true); ui.post(tick);}
    @Override protected void onPause(){ui.removeCallbacks(tick); session.visible(false); super.onPause();}
    @Override protected void onSaveInstanceState(Bundle b){super.onSaveInstanceState(b); b.putString("draft",input.getText().toString());}
    @Override protected void onDestroy(){if(isFinishing() && session.state==ChatSession.State.READY) session.unload(); super.onDestroy();}
}
