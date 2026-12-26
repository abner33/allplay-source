package dev.abner.allplay;

import android.app.Dialog;
import android.view.*;
import android.widget.*;
import java.util.ArrayList;
import static dev.abner.allplay.Ui.*;

final class PlaylistSheet extends Dialog implements MpvController.StateListener {
    private final MainActivity host;
    private final MpvController core;
    private final ListView list;
    private final TextView title;
    private final Button shuffle,skip,clear;
    private final Rows adapter=new Rows();
    private ArrayList<NativeCore.Row> rows=new ArrayList<>();
    private final PlayerState target;
    private android.app.AlertDialog confirmation;
    private long current;
    private int count=-1;
    private boolean refreshing,again;

    PlaylistSheet(MainActivity a,MpvController player) {
        super(a,android.R.style.Theme_Material_Dialog_NoActionBar);
        host=a;core=player;target=player.getState();
        LinearLayout root=new LinearLayout(a){
            @Override protected void onMeasure(int width,int height){
                int limit=(int)(a.getWindow().getDecorView().getHeight()*.72f);
                limit=Math.min(limit,a.getWindow().getDecorView().getHeight()-a.panes.top);
                if(limit>0)height=MeasureSpec.makeMeasureSpec(Math.min(limit,MeasureSpec.getSize(height)),MeasureSpec.AT_MOST);
                super.onMeasure(width,height);
            }
        };
        root.setOrientation(LinearLayout.VERTICAL);
        LinearLayout header=row(a),actions=row(a);
        root.setPadding(dp(a,12),0,dp(a,12),0);
        title=text(a,18,0xffffffff);
        flex(header,title);
        header.addView(button(a,R.string.cd_close,this::dismiss));
        root.addView(header);
        shuffle=button(a,R.string.pl_shuffle,()->{if(valid()){host.toggleShuffle();refresh();}});
        actions.addView(shuffle);
        actions.addView(button(a,R.string.pl_add,()->{if(valid()){dismiss();host.appendFiles(target);}}));
        clear=button(a,R.string.pl_clear,()->{
            if(!valid())return;
            ArrayList<NativeCore.Row> shown=rows;
            confirmation=new android.app.AlertDialog.Builder(a)
                .setMessage(R.string.pl_remove_confirm)
                .setPositiveButton(R.string.pl_clear,(d,i)->{
                    if(valid() && core.clearQueue(target,shown))host.queueCleared();
                    dismiss();
                }).setNegativeButton(R.string.action_cancel,null).show();
            Ui.fitDialog(host,confirmation);
        });
        actions.addView(clear);
        skip=button(a,R.string.pl_skip,this::skipFailed);
        actions.addView(skip);
        root.addView(scroll(a,actions));
        list=new ListView(a);
        list.setAdapter(adapter);
        TextView empty=text(a,16,MUTED);
        empty.setText(R.string.pl_empty);
        empty.setGravity(Gravity.CENTER);
        empty.setMinimumHeight(dp(a,56));
        root.addView(empty,-1,-2);
        list.setEmptyView(empty);
        root.addView(list,-1,-2);
        setContentView(root);
        setOnDismissListener(d->{
            if(confirmation!=null)confirmation.dismiss();
            core.removeStateListener(this);
        });
    }

    @Override public void show(){
        beforeSheet(this);
        super.show();
        bottom(this,host,0,.5f);
        core.addStateListener(this);
        onState(core.getState());
    }
    private boolean valid(){
        if(isShowing() && core.owns(host) && core.accepts(target))return true;
        dismiss();
        return false;
    }
    public void onClosed(){dismiss();}
    public void onState(PlayerState s){
        if(!valid())return;
        if(current!=s.entry || count!=s.playlistCount || s.playbackError!=null){
            current=s.entry;count=s.playlistCount;
            refresh();
        }else if(s.duration>0){
            int pos=s.playlistPos-list.getFirstVisiblePosition();
            if(pos>=0 && pos<list.getChildCount()){
                ViewGroup row=(ViewGroup)list.getChildAt(pos);
                ProgressBar bar=(ProgressBar)((ViewGroup)row.getChildAt(0)).getChildAt(1);
                bar.setProgress((int)(100*s.timePos/s.duration));
            }
        }
    }

    private void refresh(){
        if(refreshing){again=true;return;}
        refreshing=true;
        core.rows(items->{
            refreshing=false;
            if(!valid())return;
            if(again){again=false;refresh();return;}
            boolean first=rows.isEmpty();
            rows=items;
            boolean random=host.shuffled();
            title.setText(host.getString(R.string.pl_title,rows.size())+"\n"+
                    host.getString(random?R.string.pl_order_shuffle:R.string.pl_order));
            label(shuffle,host.getString(random?R.string.pl_unshuffle:R.string.pl_shuffle));
            shuffle.setEnabled(rows.size()>1);
            clear.setEnabled(!rows.isEmpty());
            skip.setVisibility(core.badges.isEmpty()?View.GONE:View.VISIBLE);
            adapter.notifyDataSetChanged();
            if(first) list.setSelection(Math.max(0,core.playlistPos()-1));
        });
    }
    private void skipFailed(){
        if(!valid())return;
        for(int i=1;i<=rows.size();i++){
            int pos=Math.floorMod(core.playlistPos()+i,rows.size());
            if(!core.badges.contains(rows.get(pos).entry)){change(pos,rows.get(pos).entry,false);return;}
        }
        dismiss();host.openDocument();
    }
    private void change(int pos,long id,boolean remove){
        if(!valid())return;
        if(!remove && core.inaccessible.contains(id)){dismiss();host.openDocument();return;}
        list.setEnabled(false);
        core.changeRow(target,pos,id,remove,ok->{
            if(!isShowing())return;
            list.setEnabled(true);
            if(ok && !remove){dismiss();return;}
            if(!ok)Toast.makeText(host,R.string.pl_changed,Toast.LENGTH_SHORT).show();
            refresh();
        });
    }
    private final class Rows extends BaseAdapter {
        public int getCount(){return rows.size();}
        public NativeCore.Row getItem(int i){return rows.get(i);}
        public long getItemId(int i){return getItem(i).entry;}
        @Override public boolean hasStableIds(){return true;}
        public View getView(int i,View recycled,ViewGroup parent){
            LinearLayout line=(LinearLayout)recycled;
            if(line==null){
                line=row(host);
                LinearLayout info=column(host);
                Button name=button(host,R.string.pl_unknown,()->{});
                name.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
                info.addView(name,-1,-2);
                info.addView(new ProgressBar(host,null,android.R.attr.progressBarStyleHorizontal),-1,dp(host,4));
                flex(line,info);
                line.addView(button(host,R.string.pl_remove,()->{}));
            }
            LinearLayout info=(LinearLayout)line.getChildAt(0);
            Button name=(Button)info.getChildAt(0),remove=(Button)line.getChildAt(1);
            ProgressBar progress=(ProgressBar)info.getChildAt(1);
            NativeCore.Row row=getItem(i);
            boolean active=row.entry==current,bad=core.badges.contains(row.entry);
            String title=row.name==null?host.getString(R.string.pl_unknown):row.name;
            String badge=core.inaccessible.contains(row.entry)?host.getString(R.string.pl_access)
                    :bad?host.getString(R.string.pl_fail):active?host.getString(R.string.pl_active):"";
            double duration=active?core.getDuration():row.duration;
            label(name,(i+1)+". "+title+(duration>0?"  "+LibraryRules.time(duration):"")+"  "+badge);
            name.setTextColor(bad?0xffff9999:active?ACCENT:0xffeeeeee);
            name.setOnClickListener(v->change(i,row.entry,false));
            progress.setVisibility(active?View.VISIBLE:View.GONE);
            progress.setProgress(duration>0?(int)(100*core.getTimePos()/duration):0);
            remove.setText(R.string.pl_cross);
            remove.setContentDescription(host.getString(R.string.pl_remove)+" "+title);
            remove.setOnClickListener(v->change(i,row.entry,true));
            return line;
        }
    }
}
