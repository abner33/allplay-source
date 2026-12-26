package dev.abner.allplay;

import android.app.Dialog;
import android.widget.*;
import java.util.Locale;
import java.util.function.IntConsumer;
import static dev.abner.allplay.Ui.*;

/** Playback controls are valid for exactly one queue entry and playback attempt. */
final class PlayerSheet extends Dialog implements MpvController.StateListener {
    private final MainActivity host;
    private final MpvController player;
    private final PlayerState target;
    private final LinearLayout body;
    private final int[] gains;
    private final long failures;
    private final SeekBar[] bars=new SeekBar[Prefs.EQ_BANDS];
    private final boolean sound;
    private boolean dragging,night;
    private int mode,chosen;
    private Spinner preset;

    PlayerSheet(MainActivity host,MpvController player,boolean sound){
        super(host,android.R.style.Theme_Material_Dialog_NoActionBar);
        this.host=host;
        this.sound=sound;
        this.player=player;
        target=player.getState();
        failures=player.soundFailures;
        gains=player.bands();
        body=column(host);
        int pad=dp(host,16);
        body.setPadding(pad,pad,pad,pad);
        TextView title=text(host,19,0xffffffff);
        title.setText(sound?R.string.set_eq_section:R.string.cd_speed);
        body.addView(title);
        if(sound)equalizer();else speed();
        body.addView(button(host,R.string.cd_close,this::dismiss));
        ScrollView content=new ScrollView(host);
        content.addView(body);
        setContentView(content);
        setOnDismissListener(d->player.removeStateListener(this));
    }
    @Override public void show(){
        beforeSheet(this);
        super.show();
        bottom(this,host,sound?.45f:.53f,0);
        player.addStateListener(this);
        valid();
    }
    public void onClosed(){dismiss();}
    public void onState(PlayerState s){
        if(valid() && sound && s.event==18)updateBands();
    }
    private void updateBands(){
        for(int i=0;i<bars.length;i++)if(bars[i]!=null)bars[i].setEnabled(player.bandEnabled(i));
    }
    private boolean valid(){
        if(failures==player.soundFailures && player.owns(host) && player.accepts(target))return true;
        dismiss();
        return false;
    }
    private SeekBar slider(String name,int max,int value,java.util.function.IntFunction<String> format,IntConsumer set){
        TextView label=text(host,15,0xffffffff);
        SeekBar bar=new SeekBar(host);
        bar.setMax(max);
        body.addView(label);
        body.addView(bar,-1,dp(host,48));
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            public void onStartTrackingTouch(SeekBar b){dragging=true;}
            public void onStopTrackingTouch(SeekBar b){
                dragging=false;
                if(sound && valid() && !player.chooseSound(chosen,gains,night,mode,false))dismiss();
            }
            public void onProgressChanged(SeekBar b,int v,boolean user){
                label.setText(name+"  "+format.apply(v));
                b.setContentDescription(label.getText());
                if(user && valid())set.accept(v);
            }
        });
        label.setText(name+"  "+format.apply(value));
        bar.setContentDescription(label.getText());
        bar.setProgress(value);
        return bar;
    }
    private void speed(){
        SeekBar bar=slider(host.getString(R.string.ui_speed),70,(int)Math.round((target.speed-.5)*20),
                v->String.format(Locale.US,"%.2f×",.5+v/20.),v->player.setSpeed(.5+v/20.));
        LinearLayout row=row(host);
        for(double rate:new double[]{1,1.25,1.5,2}){
            Button b=button(host,R.string.ui_speed,()->{
                if(valid()){player.setSpeed(rate);bar.setProgress((int)((rate-.5)*20));}
            });
            label(b,rate+"×");
            row.addView(b);
        }
        body.addView(scroll(host,row));
    }
    private TextView caption(String title){
        TextView label=text(host,15,0xffdddddd);
        label.setText(title);
        body.addView(label);
        return label;
    }
    private Spinner picker(String title,String[] labels,int index,java.util.function.IntPredicate change){
        caption(title);
        Spinner box=new Spinner(host);
        box.setContentDescription(title);
        ArrayAdapter<String> adapter=new ArrayAdapter<>(getContext(),android.R.layout.simple_spinner_item,labels);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        box.setAdapter(adapter);
        box.setSelection(index);
        box.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener(){
            int last=index;
            public void onNothingSelected(AdapterView<?> parent){}
            public void onItemSelected(AdapterView<?> parent,android.view.View view,int i,long id){
                if(i==last || !valid())return;
                if(change.test(i))last=i;else box.setSelection(last);
            }
        });
        body.addView(box,-1,dp(host,48));
        return box;
    }
    private boolean curve(int index,int[] next){
        if(!player.chooseSound(index,next,night,mode,dragging))return false;
        chosen=index;
        System.arraycopy(next,0,gains,0,10);
        for(int i=0;i<10;i++)if(bars[i]!=null)bars[i].setProgress(gains[i]+12);
        return true;
    }
    private void equalizer(){
        java.util.ArrayList<String> tracks=new java.util.ArrayList<>(),ids=new java.util.ArrayList<>();
        String current=player.audioProperty("aid");
        String count=player.audioProperty("track-list/count");
        for(int i=0;count!=null && i<Integer.parseInt(count);i++){
            String key="track-list/"+i+"/";
            if(!"audio".equals(player.audioProperty(key+"type")))continue;
            String id=player.audioProperty(key+"id");
            ids.add(id);
            String name=host.getString(R.string.audio_number,id);
            String lang=player.audioProperty(key+"lang"),codec=player.audioProperty(key+"codec");
            if(lang!=null && !lang.isEmpty() && !"und".equals(lang))name+=" · "+lang;
            if(codec!=null && !codec.isEmpty())name+=" · "+codec.toUpperCase(Locale.ROOT);
            tracks.add(name);
        }
        if(ids.isEmpty()){caption(host.getString(R.string.no_audio_tracks));return;}
        picker(host.getString(R.string.audio_track),tracks.toArray(new String[0]),Math.max(0,ids.indexOf(current)),
                i->player.audioOption(target,"aid",ids.get(i)));
        night=player.nightMode();
        mode=player.gainMode();
        chosen=player.preset();
        String[] names=host.getResources().getStringArray(R.array.eq_presets);
        if(chosen>=names.length){
            names=java.util.Arrays.copyOf(names,chosen+1);
            for(int i=Prefs.EQ_PRESET_CUSTOM+1;i<names.length;i++)names[i]=host.getString(R.string.old_preset,i-Prefs.EQ_PRESET_CUSTOM);
        }
        preset=picker(host.getString(R.string.ui_preset),names,chosen,i->i==chosen || curve(i,Prefs.curve(host,i)));
        Switch quiet=new Switch(getContext());
        quiet.setText(host.getString(R.string.night_mode));
        quiet.setChecked(night);
        quiet.setOnCheckedChangeListener((v,on)->{
            if(on==night || !valid())return;
            if(!player.chooseSound(chosen,gains,on,mode,false)){v.setChecked(night);return;}
            night=on;
        });
        quiet.setMinHeight(dp(host,56));
        body.addView(quiet,-1,-2);
        picker(host.getString(R.string.match_volume),new String[]{host.getString(R.string.sub_off),host.getString(R.string.gain_track),host.getString(R.string.gain_album)},mode,i->{
            if(!player.chooseSound(chosen,gains,night,i,false))return false;
            mode=i;return true;
        });
        caption(host.getString(R.string.gain_hint)).setPadding(0,0,0,dp(host,16));
        for(int i=0;i<10;i++){
            int index=i;
            double hz=31.25*(1<<i);
            bars[i]=slider((i<2?Double.toString(hz):Integer.toString((int)hz))+" Hz",24,gains[i]+12,
                v->(v>12?"+":"")+(v-12)+" dB",v->{
                    int[] next=gains.clone();next[index]=v-12;
                    if(curve(Prefs.EQ_PRESET_CUSTOM,next))preset.setSelection(chosen);
                    else bars[index].setProgress(gains[index]+12);
                });
        }
        updateBands();
        String delay=player.audioProperty("audio-delay");
        int[] ms={delay==null?0:(int)Math.round(Double.parseDouble(delay)*1000)};
        timing(host.getString(R.string.audio_delay),100,()->ms[0],step->{
            int next=Math.max(-10000,Math.min(10000,ms[0]+step));
            if(player.audioOption(target,"audio-delay",Double.toString(next/1000.)))ms[0]=next;
        });
        if(target.audioOnly && host.scenes()!=null){
            timing(host.getString(R.string.music_sync),10,()->host.scenes().offset,step->host.scenes().syncBy(step));
            caption(host.getString(R.string.scene_sync_hint));
        }
        Button reset=button(host,R.string.set_reset_defaults,()->{
            if(!valid())return;
            player.resetSound();
            player.audioOption(target,"audio-delay","0");
            dismiss();
        });
        label(reset,host.getString(R.string.sound_reset));
        body.addView(reset);
    }
    private void timing(String title,int step,java.util.function.IntSupplier value,IntConsumer change){
        TextView caption=caption("");
        Runnable refresh=()->caption.setText(title+"  "+value.getAsInt()+" ms");
        refresh.run();
        LinearLayout group=row(host);
        for(int d:new int[]{-step,step}){
            Button b=button(host,R.string.ui_sound,()->{if(valid()){change.accept(d);refresh.run();}});
            label(b,(d>0?"+":"")+d+" ms");
            group.addView(b);
        }
        body.addView(group);
    }
}
