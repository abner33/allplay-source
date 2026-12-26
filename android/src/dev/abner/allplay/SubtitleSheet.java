package dev.abner.allplay;

import android.app.*;
import android.view.*;
import android.widget.*;
import java.util.*;
import static dev.abner.allplay.Ui.*;

final class SubtitleSheet extends Dialog implements MpvController.StateListener {
    private final MainActivity host;
    private final MpvController core;
    private final NativeCore mpv;
    private final PlayerState target;
    private AlertDialog chooser;
    private final LinearLayout body;
    private final Button visibility;
    private double position;
    private NativeCore.SubtitleMatch[] matches;
    private int tracks;
    private boolean preview;
    private final Set<String> textFiles=new LinkedHashSet<>();

    SubtitleSheet(MainActivity a,MpvController controller){
        super(a,android.R.style.Theme_Material_Dialog_NoActionBar);
        host=a;core=controller;mpv=core.subtitleCore();
        target=core.getState();
        position=Prefs.subPosition(a);
        body=column(a);
        body.setPadding(dp(a,14),0,dp(a,14),dp(a,14));
        visibility=button(a,R.string.sub_visible_on,()->act(()->{
            boolean on=!core.getSubVisible();
            core.setSubVisible(on);
            visibilityLabel();
        }));
        ScrollView scroller=new ScrollView(a);
        scroller.addView(body);
        setContentView(scroller);
        setOnDismissListener(d->{
            core.removeStateListener(this);
            if(chooser!=null)chooser.dismiss();
            if(preview)host.subtitlePreview(this,false);
            preview=false;
        });
    }
    private void act(Runnable action){
        if(!isShowing() || !core.owns(host) || !core.subtitleAction(target,action))dismiss();
    }
    private void visibilityLabel(){
        label(visibility,host.getString(core.getSubVisible()?R.string.sub_visible_on:R.string.sub_visible_off));
    }
    @Override public void show(){
        beforeSheet(this);
        super.show();
        bottom(this,host,.45f,0);
        core.addStateListener(this);
        act(()->{preview=true;preview();draw();});
    }
    private void preview(){host.subtitlePreview(this,true);}
    public void onClosed(){dismiss();}
    public void onTracksChanged(){if(isShowing())act(this::draw);}
    public void onState(PlayerState state){
        if(!isShowing())return;
        if(!core.accepts(target) || state.idle){dismiss();return;}
        if(matches!=core.candidates || (state.event==25 && tracks!=core.subTrackCount()))draw();
    }
    private void heading(int res){
        TextView v=text(host,16,0xffeeeeee);
        v.setText(res);
        v.setPadding(0,dp(host,10),0,dp(host,4));
        body.addView(v);
    }
    private void draw(){
        body.removeAllViews();
        LinearLayout header=row(host);
        TextView title=text(host,19,0xffffffff);
        title.setText(R.string.cd_subtitle);
        header.addView(title,new LinearLayout.LayoutParams(-2,-2,1));
        if(visibility.getParent()!=null)((ViewGroup)visibility.getParent()).removeView(visibility);
        visibilityLabel();
        header.addView(visibility);
        header.addView(button(host,R.string.cd_close,this::dismiss));
        HorizontalScrollView heading=scroll(host,header);
        heading.setFillViewport(true);
        body.addView(heading);
        LinearLayout actions=row(host);
        tracks=core.subTrackCount();
        if(tracks>0)actions.addView(button(host,R.string.sub_adjust_mode,()->act(()->{dismiss();host.enterSubtitleMode();})));
        matches=core.candidates;
        boolean suggest=core.folder==null || (!core.folder.granted && !core.folder.blocked);
        if(suggest && matches.length==0)heading(R.string.sub_permission_hint);
        if(suggest)actions.addView(button(host,R.string.sub_grant_folder,()->act(()->{dismiss();host.requestFolder();})));
        actions.addView(button(host,R.string.sub_open_file,()->act(()->{dismiss();host.openSubtitle();})));
        body.addView(scroll(host,actions));
        textFiles.clear();
        if(tracks==0)heading(R.string.sub_empty);
        else {
            tracks("sid",false);
            tracks("secondary-sid",true);
            if(!textFiles.isEmpty()){
                Button encode=button(host,R.string.sub_encode,()->act(this::encoding));
                encode.setEnabled(!mpv.changingEncoding);
                body.addView(encode);
            }
        }
        if(matches.length>0){
            heading(R.string.sub_folder);
            for(NativeCore.SubtitleMatch match:matches){
                String name=core.folder.subs.get((int)match.id).name;
                Button add=button(host,R.string.sub_open_file,()->act(()->{
                    if(matches!=core.candidates || !java.util.Arrays.asList(matches).contains(match)){dismiss();host.subtitleResult(NativeCore.SUB_CHANGED,null);return;}
                    dismiss();
                    core.attachCandidate(match,rc->host.subtitleResult(rc,name));
                }));
                label(add,Ui.subtitleTitle(host,match.title)+" · "+name);
                body.addView(add);
            }
            if(suggest){
                TextView hint=text(host,13,MUTED);
                hint.setText(R.string.sub_permission_hint);
                body.addView(hint);
            }
        }
        if(tracks>0){
            delay();
            slider(R.string.sub_size,20,800,(int)Math.round(Prefs.subScale(host)*100),v->core.setSubScale(v/100.0));
            slider(R.string.sub_pos,0,150,(int)position,v->{position=v;core.setSubPos(position);preview();});
        }
    }
    private void tracks(String key,boolean secondary){
        heading(secondary?R.string.sub_secondary:R.string.sub_primary);
        RadioGroup group=new RadioGroup(host);
        body.addView(group);
        String active=mpv.getPropertyString(key);
        if(active==null || active.equals("auto"))active="no";
        option(group,key,"no",active,host.getString(R.string.sub_off),true);
        Integer count=mpv.getPropertyInt("track-list/count");
        for(int i=0;count!=null && i<count;i++){
            String prefix="track-list/"+i+"/";
            if(!"sub".equals(mpv.getPropertyString(prefix+"type")))continue;
            String id=mpv.getPropertyString(prefix+"id");
            if(id==null)continue;
            String codec=mpv.getPropertyString(prefix+"codec");
            String lang=mpv.getPropertyString(prefix+"lang");
            String name=mpv.getPropertyString(prefix+"title");
            boolean external=mpv.getPropertyBoolean(prefix+"external");
            boolean bitmap=codec==null || codec.isEmpty() || LibraryRules.bitmap(codec);
            Set<String> parts=new LinkedHashSet<>();
            if(lang!=null && !lang.equals("und")) {
                Locale locale=Locale.forLanguageTag(lang);
                String display=locale.getDisplayLanguage(host.getResources().getConfiguration().getLocales().get(0));
                parts.add(display.isEmpty()?lang:display);
            }
            if(name!=null && !name.isEmpty() && !name.startsWith("allplay://"))
                for(String part:Ui.subtitleTitle(host,name).split(" · "))parts.add(part);
            if(parts.isEmpty())parts.add(host.getString(R.string.sub_unknown));
            if(mpv.getPropertyBoolean(prefix+"forced"))parts.add(host.getString(R.string.sub_forced));
            if(mpv.getPropertyBoolean(prefix+"hearing-impaired"))parts.add(host.getString(R.string.sub_sdh));
            if(mpv.getPropertyBoolean(prefix+"default"))parts.add(host.getString(R.string.sub_default));
            if(codec!=null)parts.add("subrip".equalsIgnoreCase(codec)?"SRT":codec.toUpperCase(Locale.ROOT));
            parts.add(host.getString(external?R.string.sub_ext:R.string.sub_int));
            if(external)for(NativeCore.External f:mpv.external.values())if(f.ids.contains(id)){
                parts.add(f.name);
                if(!bitmap)textFiles.add(f.url);
            }
            String label=android.text.TextUtils.join(" · ",parts);
            if(secondary && bitmap) label=host.getString(R.string.sub_bitmap_disabled,label);
            option(group,key,id,active,label,!secondary||!bitmap);
        }
    }
    private void option(RadioGroup group,String key,String id,String active,String name,boolean enabled){
        RadioButton b=new RadioButton(host);
        b.setId(View.generateViewId());
        b.setMinHeight(dp(host,48));b.setMinWidth(dp(host,48));
        b.setTextColor(enabled?0xffeeeeee:MUTED);
        label(b,name);
        b.setEnabled(enabled);
        group.addView(b,-1,-2);
        b.setChecked(id.equals(active));
        b.setOnClickListener(v->act(()->{
            String other=key.equals("sid")?"secondary-sid":"sid";
            if(!id.equals("no") && id.equals(mpv.getPropertyString(other))){
                Toast.makeText(host,R.string.sub_same,Toast.LENGTH_SHORT).show();
            }else if(!core.selectSub(target,key,id)){dismiss();return;}
            draw();
        }));
    }
    private void encoding(){
        ArrayList<NativeCore.External> files=new ArrayList<>();
        for(String url:textFiles)if(mpv.external.containsKey(url))files.add(mpv.external.get(url));
        if(files.size()==1){encoding(files.get(0));return;}
        String[] labels=new String[files.size()];
        for(int i=0;i<files.size();i++)labels[i]=files.get(i).name;
        chooser=new AlertDialog.Builder(host).setTitle(R.string.sub_encode)
                .setItems(labels,(d,i)->act(()->encoding(files.get(i)))).show();
        Ui.fitDialog(host,chooser);
    }
    private void encoding(NativeCore.External file){
        String[] values={"CP949","Shift_JIS","Windows-1252","UTF-8"};
        String[] labels={host.getString(R.string.sub_kr),host.getString(R.string.sub_ja),
                host.getString(R.string.sub_west),host.getString(R.string.sub_utf)};
        chooser=new AlertDialog.Builder(host).setTitle(file.name).setItems(labels,(d,i)->act(()->{
            dismiss();
            core.reread(file,values[i],rc->host.subtitleResult(rc,file.name));
        })).show();
        Ui.fitDialog(host,chooser);
    }
    private void delay(){
        LinearLayout controls=row(host);
        Double current=mpv.getPropertyDouble("sub-delay");
        double[] value={current==null?0:current};
        TextView title=text(host,16,ACCENT);
        title.setText(host.getString(R.string.sub_delay,value[0]));
        body.addView(title);
        for(double step:new double[]{-.5,-.1,0,.1,.5}){
            Button b=button(host,R.string.action_reset,()->act(()->{
                value[0]=step==0?0:Math.rint((value[0]+step)*10)/10;
                mpv.setPropertyDouble("sub-delay",value[0]);
                title.setText(host.getString(R.string.sub_delay,value[0]));
            }));
            if(step!=0)label(b,host.getString(R.string.sub_steps,step));
            controls.addView(b);
        }
        body.addView(scroll(host,controls));
    }
    private void slider(int res,int min,int max,int value,java.util.function.IntConsumer change){
        TextView label=text(host,16,ACCENT);
        label.setText(host.getString(res,value));
        body.addView(label);
        SeekBar bar=new SeekBar(host);
        bar.setMax(max-min);
        bar.setProgress(value-min);
        bar.setContentDescription(label.getText());
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            public void onProgressChanged(SeekBar b,int v,boolean user){
                if(user){
                    label.setText(host.getString(res,min+v));
                    b.setContentDescription(label.getText());
                    act(()->change.accept(min+v));
                }
            }
            public void onStartTrackingTouch(SeekBar b){}
            public void onStopTrackingTouch(SeekBar b){}
        });
        body.addView(bar,-1,dp(host,48));
    }
}
