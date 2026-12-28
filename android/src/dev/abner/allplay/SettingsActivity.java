package dev.abner.allplay;

import android.app.Activity;
import android.os.Bundle;
import android.content.Intent;
import android.net.Uri;
import android.util.TypedValue;
import android.view.*;
import android.widget.*;

public final class SettingsActivity extends Activity {
    private static final String PRIVACY_URL="https://abner33.github.io/allplay-privacy/";
    private LinearLayout container;
    private android.app.AlertDialog dialog;
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle(getString(R.string.settings_title));

        ScrollView scroll = new ScrollView(this);
        scroll.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        scroll.setFillViewport(true);

        container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        container.setPadding(pad, pad, pad, pad);
        container.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        scroll.addView(container);
        setContentView(scroll);
        scroll.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->{
            if(or>ol && (r-l!=or-ol || b-t!=ob-ot))closeDialogs();
        });
        Ui.insets(this,scroll,null);
        Ui.back(this,this::finish);
        buildRows();
    }

    private void buildRows() {
        container.removeAllViews();
        container.addView(Ui.button(this,R.string.cd_back,this::finish));
        android.widget.TextView heading=Ui.text(this,22,0xffffffff);
        heading.setText(R.string.settings_title);
        container.addView(heading);


        section(R.string.ui_playback);
        if(PipControls.supported(this))addSwitchRow(getString(R.string.ui_pip_auto),"autoPip",
                getSharedPreferences(Prefs.FILE,0).getBoolean("autoPip",false));
        // 더블탭 시크 점프(초): int 5~60
        addIntRow(getString(R.string.set_seek_jump), Prefs.K_SEEK_JUMP_SEC,
                Prefs.MIN_SEEK_JUMP_SEC, Prefs.MAX_SEEK_JUMP_SEC, 1,
                Prefs.seekJumpSec(this), getString(R.string.seconds));

        // 가로 탐색 가속 민감도(낮을수록 민감): float 2~8, 0.5 step
        addFloatRow(getString(R.string.set_seek_accel), Prefs.K_SEEK_ACCEL_DIV,
                Prefs.MIN_SEEK_ACCEL_DIV, Prefs.MAX_SEEK_ACCEL_DIV, 0.5f,
                Prefs.seekAccelDiv(this), "%.1f");

        // 배속 순환 상한: 1.5/2.0/3.0/4.0
        addSpeedRow(getString(R.string.set_speed_max), Prefs.speedMax(this));

        // 컨트롤 자동 숨김(ms): int 1500~10000, 500 step
        addIntRow(getString(R.string.set_overlay_timeout), Prefs.K_OVERLAY_TIMEOUT_MS,
                Prefs.MIN_OVERLAY_TIMEOUT_MS, Prefs.MAX_OVERLAY_TIMEOUT_MS, 500,
                Prefs.overlayTimeoutMs(this), "%dms");

        // 볼륨/밝기 감도: float 2~10, 0.5 step
        addFloatRow(getString(R.string.set_vol_bright_sens), Prefs.K_VOL_BRIGHT_SENS,
                Prefs.MIN_VOL_BRIGHT_SENS, Prefs.MAX_VOL_BRIGHT_SENS, 0.5f,
                Prefs.volBrightSensitivity(this), "%.1f");

        // 더블탭 좌/우 존 사용: boolean
        addSwitchRow(getString(R.string.set_double_tap_zone), Prefs.K_DOUBLE_TAP_ZONE,
                Prefs.doubleTapZoneEnabled(this));

        section(R.string.cd_subtitle);
        // 자막 글자 크기: int 30~90
        addIntRow(getString(R.string.set_sub_font), Prefs.K_SUB_FONT_SIZE,
                Prefs.MIN_SUB_FONT_SIZE, Prefs.MAX_SUB_FONT_SIZE, 1,
                Prefs.subFontSize(this), "%d");


        android.content.SharedPreferences prefs=getSharedPreferences(Prefs.FILE,0);
        String[] codes={"","ko","en","ja"};
        choice(R.string.lib_sub_lang,new int[]{R.string.lib_sys_lang,R.string.lib_lang_ko,R.string.lib_lang_en,R.string.lib_lang_ja},
                java.util.Arrays.asList(codes).indexOf(prefs.getString("subtitleLanguage","")),i->{
                    if(i==0)prefs.edit().remove("subtitleLanguage").apply();
                    else prefs.edit().putString("subtitleLanguage",codes[i]).apply();
                });
        String[] enc={"","CP949","Shift_JIS","Windows-1252","UTF-8"};
        choice(R.string.ui_encode,new int[]{R.string.ui_auto,R.string.sub_kr,R.string.sub_ja,R.string.sub_west,R.string.sub_utf},
                java.util.Arrays.asList(enc).indexOf(prefs.getString("subtitleEncoding","")),
                i->prefs.edit().putString("subtitleEncoding",enc[i]).apply());

        section(R.string.ui_music);
        addSwitchRow(getString(R.string.scene_calm),"reduceMotion",prefs.getBoolean("reduceMotion",Anim.scale(this)==0));
        choice(R.string.scene_auto,new int[]{R.string.scene_off,R.string.scene_song,R.string.scene_section},
                prefs.getInt("sceneAuto",0),i->Prefs.apply(this,"sceneAuto",i));
        for(int output:new int[]{R.string.scene_speaker,R.string.scene_wired,R.string.scene_bt,R.string.scene_usb}){
            String key="sync."+getResources().getResourceEntryName(output);
            addIntRow(getString(R.string.ui_sync)+" · "+getString(output),key,-300,300,1,prefs.getInt(key,0),"%+d ms");
        }
        TextView hint=Ui.text(this,14,Ui.MUTED);
        hint.setText(R.string.scene_sync_hint);
        container.addView(hint);

        section(R.string.ui_storage);
        if(android.os.Build.VERSION.SDK_INT>=30){
            container.addView(Ui.button(this,R.string.dupes,()->StorageActivity.open(this,true)));
            container.addView(Ui.button(this,R.string.trash_title,()->StorageActivity.open(this,false)));
        }else{
            TextView unavailable=Ui.text(this,15,Ui.MUTED);
            unavailable.setText(getString(R.string.dupes)+" · "+getString(R.string.trash_title)+"\n"+getString(R.string.trash_unsupported));
            container.addView(unavailable);
        }
        section(R.string.ui_folders);
        java.util.Set<String> roots=MediaCatalog.roots(this);
        if(roots.isEmpty()){
            TextView empty=Ui.text(this,15,Ui.MUTED);
            empty.setText(R.string.ui_no_folders);
            container.addView(empty);
        }
        for(String url:roots){
            Uri tree=Uri.parse(url);
            String name=tree.getLastPathSegment();
            if(name==null)name=url;
            name=name.substring(Math.max(name.lastIndexOf('/'),name.lastIndexOf(':'))+1);
            Button remove=Ui.button(this,R.string.folder_remove,()->confirm(R.string.folder_remove,()->folder(null,url)));
            Ui.label(remove,name+" · "+getString(R.string.folder_remove));
            container.addView(remove);
        }
        container.addView(Ui.button(this,R.string.action_add_folder,()->startActivityForResult(
            new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION |
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION),1)));
        access=Ui.button(this,R.string.ui_access,()->startActivity(new Intent(
                android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:"+getPackageName()))));
        container.addView(access);
        updateAccess();
        container.addView(Ui.button(this,R.string.privacy_policy,()->{
            try{
                startActivity(new Intent(Intent.ACTION_VIEW,Uri.parse(PRIVACY_URL)));
            }catch(android.content.ActivityNotFoundException | SecurityException e){
                Toast.makeText(this,R.string.browser_unavailable,Toast.LENGTH_LONG).show();
            }
        }));
        container.addView(Ui.button(this,R.string.licenses,()->startActivity(new Intent(this,LicenseActivity.class))));
        container.addView(Ui.button(this,R.string.set_reset_defaults,()->confirm(R.string.ui_restore,()->{
            boolean shuffled=Prefs.playbackMode(this)==MpvController.MODE_SHUFFLE;
            if(!Prefs.resetDefaults(this)){
                Toast.makeText(this,getString(R.string.reset_failed),Toast.LENGTH_LONG).show();
                return;
            }
            MpvController player=MpvController.peek();
            if(player!=null && player.isReady()){
                player.resetSound();
                player.setSubFontSize(Prefs.subFontSize(this));
                player.applySubScale();
                player.applyPlaybackMode(Prefs.playbackMode(this));
                if(shuffled)player.unshuffle();
            }
            buildRows();
        })));
    }
    private Button access;
    @Override protected void onResume(){
        super.onResume();
        updateAccess();
    }
    private void updateAccess(){
        int n=0;
        for(String type:new String[]{"VIDEO","AUDIO"}){
            String perm=android.os.Build.VERSION.SDK_INT>=33?"android.permission.READ_MEDIA_"+type:"android.permission.READ_EXTERNAL_STORAGE";
            if(checkSelfPermission(perm)==0)n++;
        }
        boolean partial=n==1 || android.os.Build.VERSION.SDK_INT>=34 &&
                checkSelfPermission("android.permission.READ_MEDIA_VISUAL_USER_SELECTED")==0;
        Ui.label(access,getString(R.string.ui_access)+" · "+getString(n==2?R.string.ui_media_on:partial?R.string.ui_partial:R.string.ui_media_off));
        access.setTextColor(n<2?0xffff9898:Ui.ACCENT);
    }
    private void section(int title){
        TextView v=Ui.text(this,18,Ui.ACCENT);
        v.setPadding(0,dp(18),0,dp(8));
        v.setText(title);
        container.addView(v);
    }
    private void confirm(int message,Runnable action){
        android.app.AlertDialog.Builder b=new android.app.AlertDialog.Builder(this).setTitle(message);
        if(message==R.string.ui_restore)b.setMessage(R.string.ui_reset_help);
        dialog=b.setNegativeButton(R.string.action_cancel,null)
                .setPositiveButton(R.string.ui_yes,(d,i)->action.run()).show();
    }
    private void choice(int title,int[] labels,int current,java.util.function.IntConsumer save){
        String[] names=new String[labels.length];
        for(int i=0;i<names.length;i++)names[i]=getString(labels[i]);
        Button b=Ui.button(this,title,()->{});
        String prefix=getString(title)+" · ";
        Ui.label(b,prefix+names[Math.max(0,Math.min(current,names.length-1))]);
        b.setOnClickListener(v->dialog=new android.app.AlertDialog.Builder(this).setTitle(title).setItems(names,(d,i)->{
            save.accept(i);
            Ui.label(b,prefix+names[i]);
        }).show());
        container.addView(b);
    }
    private void folder(Uri tree,String old){
        ResumeStore.folderTask(tree,()->{
            try{
                MediaCatalog.register(getApplicationContext(),tree,old);
                runOnUiThread(()->{if(!isDestroyed())buildRows();});
            }catch(RuntimeException e){
                runOnUiThread(()->Toast.makeText(this,R.string.lib_folder_error,Toast.LENGTH_LONG).show());
            }
        });
    }
    @Override protected void onActivityResult(int request,int result,Intent data){
        super.onActivityResult(request,result,data);
        if(request==1 && result==RESULT_OK && data!=null && data.getData()!=null)folder(data.getData(),null);
    }
    @Override public void onConfigurationChanged(android.content.res.Configuration c){
        super.onConfigurationChanged(c);
        closeDialogs();
        container.setPadding(dp(16),dp(16),dp(16),dp(16));
        buildRows();
    }
    private void closeDialogs(){
        if(dialog!=null)dialog.dismiss();
    }

    /** 정수 SeekBar 행: progress = (value-min)/step, value = min + progress*step. */
    private void addIntRow(String label, final String key,
                           final int min, final int max, final int step,
                           int current, final String valueFmt) {
        final TextView value = rowHeader(label);
        value.setText(String.format(valueFmt, current));

        SeekBar bar = new SeekBar(this);
        final int steps = (max - min) / step;
        bar.setMax(steps);
        bar.setProgress((current - min) / step);
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                int v = min + progress * step;
                value.setText(String.format(valueFmt, v));
                sb.setContentDescription(label+" "+value.getText());
                Prefs.apply(SettingsActivity.this, key, v);
                MpvController live=MpvController.peek();
                if(live!=null && live.isReady() && Prefs.K_SUB_FONT_SIZE.equals(key))live.setSubFontSize(v);
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {}
            @Override public void onStopTrackingTouch(SeekBar sb) {}
        });
        bar.setMinimumHeight(dp(48));
        bar.setContentDescription(label+" "+value.getText());
        container.addView(bar, wide());
        addDivider();
    }

    /** 실수 SeekBar 행: 고정 step 해상도로 매핑. */
    private void addFloatRow(String label, final String key,
                             final float min, final float max, final float step,
                             float current, final String valueFmt) {
        final TextView value = rowHeader(label);
        value.setText(String.format(valueFmt, current));

        SeekBar bar = new SeekBar(this);
        final int steps = Math.round((max - min) / step);
        bar.setMax(steps);
        bar.setProgress(Math.round((current - min) / step));
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                float v = min + progress * step;
                value.setText(String.format(valueFmt, v));
                sb.setContentDescription(label+" "+value.getText());
                Prefs.apply(SettingsActivity.this, key, v);
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {}
            @Override public void onStopTrackingTouch(SeekBar sb) {}
        });
        bar.setMinimumHeight(dp(48));
        bar.setContentDescription(label+" "+value.getText());
        container.addView(bar, wide());
        addDivider();
    }

    /** 배속 상한: 이산 계단({@link Prefs#SPEED_MAX_STEPS}) 중 선택. */
    private void addSpeedRow(String label, float current) {
        final float[] steps = Prefs.SPEED_MAX_STEPS;
        final TextView value = rowHeader(label);
        value.setText(String.format("%.1fx", current));

        SeekBar bar = new SeekBar(this);
        bar.setMax(steps.length - 1);
        bar.setProgress(indexOfSpeed(steps, current));
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                float v = steps[progress];
                value.setText(String.format("%.1fx", v));
                sb.setContentDescription(label+" "+value.getText());
                Prefs.apply(SettingsActivity.this, Prefs.K_SPEED_MAX, v);
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {}
            @Override public void onStopTrackingTouch(SeekBar sb) {}
        });
        bar.setMinimumHeight(dp(48));
        bar.setContentDescription(label+" "+value.getText());
        container.addView(bar, wide());
        addDivider();
    }

    /** 토글 행. */
    private void addSwitchRow(String label, final String key, boolean current) {
        Switch sw = new Switch(this);
        sw.setText(label);
        sw.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        sw.setChecked(current);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        sw.setLayoutParams(lp);
        sw.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(android.widget.CompoundButton b, boolean checked) {
                Prefs.apply(SettingsActivity.this, key, checked);
            }
        });
        sw.setMinHeight(dp(48));
        container.addView(sw);
        addDivider();
    }

    // --- 공통 UI ---

    /** 라벨(좌) + 현재값(우) 한 줄을 만들고 값 TextView를 반환. */
    private TextView rowHeader(String label) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(12);
        row.setLayoutParams(rlp);

        TextView name = new TextView(this);
        name.setText(label);
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        name.setLayoutParams(nlp);

        TextView value = new TextView(this);
        value.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        value.setGravity(Gravity.END);

        row.addView(name);
        row.addView(value);
        container.addView(row);
        return value;
    }

    private void addDivider() {
        View d = new View(this);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        lp.topMargin = dp(12);
        d.setLayoutParams(lp);
        d.setBackgroundColor(0x22FFFFFF);
        container.addView(d);
    }

    private LinearLayout.LayoutParams wide() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(4);
        return lp;
    }

    private static int indexOfSpeed(float[] steps, float v) {
        int best = 0;
        float bestDist = Math.abs(v - steps[0]);
        for (int i = 1; i < steps.length; i++) {
            float d = Math.abs(v - steps[i]);
            if (d < bestDist) { bestDist = d; best = i; }
        }
        return best;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
