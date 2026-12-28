package dev.abner.allplay;

import android.app.*;
import android.content.*;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.view.*;
import android.widget.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import static dev.abner.allplay.TrashPolicy.*;
import static dev.abner.allplay.Ui.*;

/** Internal only. Selection, review and Android consent are distinct steps. */
public final class StorageActivity extends Activity {
    static final int REVIEW=4;
    private static final ExecutorService IO=Executors.newSingleThreadExecutor();
    private static final Map<String,List<Row>> launches=new HashMap<>();
    private LinearLayout root;
    private CancellationSignal work;
    private TrashPolicy active;
    private boolean waiting,checking,blocked;
    private TrashPolicy reviewed;
    private List<List<Row>> duplicateGroups;
    private void screenOn(boolean on){
        if(on)getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }
    private String request;
    private int number;
    private static final Handler MAIN=new Handler(Looper.getMainLooper());

    static void reconcile(Context app){
        IO.execute(()->{
            try{
                MediaFiles f=new MediaFiles(app,new CancellationSignal());
                stopMoved(app,f.journal.list(f,true));
            }catch(Exception ignored){} // leave journal intact for next open
        });
    }
    private static void stopMoved(Context app,List<Row> rows){
        if(rows.isEmpty())return;
        MAIN.post(()->{
            MpvController player=MpvController.peek();
            PlayerState state=player==null?null:player.getState();
            if(state==null || state.source==null || state.idle)return;
            IO.execute(()->{
                MediaFiles f=new MediaFiles(app,new CancellationSignal());
                if(f.affected(state.source.uri,rows))MAIN.post(()->player.stopTrashed(state));
            });
        });
    }
    private final Set<String> selected=new HashSet<>();

    static void open(Activity host,boolean duplicates){
        host.startActivity(new Intent(host,StorageActivity.class).putExtra("scan",duplicates));
    }
    static void move(Activity host,Collection<Row> items){
        if(items.isEmpty()||items.size()>LIMIT)return;
        String token=UUID.randomUUID().toString();
        launches.put(token,new ArrayList<>(items));
        host.startActivityForResult(new Intent(host,StorageActivity.class).putExtra("selection",token),REVIEW);
    }
    @Override protected void onCreate(Bundle saved){
        super.onCreate(saved);
        if(Build.VERSION.SDK_INT<30){finish();return;}
        root=column(this);
        root.setBackgroundColor(BG);
        setContentView(root);
        insets(this,root,null);
        back(this,this::onBackPressed);
        if(saved!=null && saved.containsKey("request")){
            request=saved.getString("request");
            number=saved.getInt("number");
            waiting=true;
            page(R.string.trash_pending);
            return;
        }
        String token=getIntent().getStringExtra("selection");
        boolean duplicate=getIntent().getBooleanExtra("scan",false);
        if(token!=null){
            List<Row> items=launches.remove(token);
            if(items==null){finish();return;}
            work(f->f.selection(items),groups->{
                if(groups.isEmpty())message(items.size()==1?R.string.trash_no:R.string.trash_changed);
                else confirm(new TrashPolicy(groups,true),groups.size()!=items.size());
            });
        }else if(duplicate){
            MediaFiles files=new MediaFiles(this,new CancellationSignal());
            if(!files.canRead(LibraryRules.MOVIE)&&!files.canRead(LibraryRules.AUDIO))message(R.string.trash_denied);
            else work(MediaFiles::duplicates,this::copies);
        }
        else work(MediaFiles::trash,rows->{stopMoved(getApplicationContext(),rows);trash(rows);});
    }
    @Override protected void onSaveInstanceState(Bundle state){
        if(waiting){
            state.putString("request",request);
            state.putInt("number",number);
        }
        super.onSaveInstanceState(state);
    }
    private interface Job<T>{T run(MediaFiles files)throws Exception;}
    private <T> void work(Job<T> job,Consumer<T> done){
        page(R.string.storage_check);
        root.addView(new ProgressBar(this));
        CancellationSignal token=new CancellationSignal();
        screenOn(true);
        work=token;
        IO.execute(()->{
            try{
                token.throwIfCanceled();
                T value=job.run(new MediaFiles(getApplicationContext(),token));
                runOnUiThread(()->{
                    if(work!=token || isFinishing() || isDestroyed())return;
                    screenOn(false);
                    work=null;
                    done.accept(value);
                });
            }catch(Exception e){
                runOnUiThread(()->{
                    if(work!=token)return;
                    screenOn(false);
                    work=null;
                    release();
                    declined(R.string.library_load_failed);
                });
            }
        });
    }
    @Override protected void onStop(){
        if(work!=null && !isChangingConfigurations())finish();
        super.onStop();
    }
    @Override public void finish(){
        if(checking)return;
        cancelWork();
        if(!waiting)release();
        super.finish();
    }
    @Override protected void onDestroy(){
        cancelWork();
        if(!checking)release();
        super.onDestroy();
    }
    @Override public void onBackPressed(){
        if(checking || (waiting && active!=null))return;
        if(duplicateGroups!=null && (reviewed!=null || work!=null)){
            cancelWork();
            release();
            copies(duplicateGroups);
        }else finish();
    }
    private void declined(int reason){
        if(duplicateGroups==null)message(reason);
        else{
            copies(duplicateGroups);
            Toast.makeText(this,reason,Toast.LENGTH_SHORT).show();
        }
    }
    private void cancelWork(){
        if(work==null)return;
        screenOn(false);
        NativeCore.cancel(work);
        work=null;
        if(active==null || waiting)return;
        String key=request;
        int code=number;
        Context app=getApplicationContext();
        IO.execute(()->{
            try{new TrashJournal(app).answer(key,code,false);}catch(Exception ignored){}
        });
    }
    private void release(){
        TrashPolicy.finish(active);
        active=null;
    }

    private TextView label(String text,int size,int color){
        TextView view=text(this,size,color);
        int pad=dp(this,12);
        view.setPadding(pad,pad,pad,pad);
        view.setText(text);
        return view;
    }
    private void page(int title){
        reviewed=null;
        root.removeAllViews();
        LinearLayout bar=row(this);
        if(!checking)bar.addView(button(this,R.string.cd_close,title==R.string.storage_check?this::onBackPressed:this::finish));
        flex(bar,label(getString(title),18,0xffffffff));
        root.addView(bar);
    }
    private void message(int text){
        page(R.string.ui_storage);
        root.addView(label(getString(text),16,MUTED));
    }
    private String bytes(long n){return android.text.format.Formatter.formatFileSize(this,n);}
    private final Map<String,String> volumes=new HashMap<>();
    private String volume(String id){
        if("external_primary".equals(id))return getString(R.string.trash_internal);
        return volumes.computeIfAbsent(id,k->{
            for(android.os.storage.StorageVolume v:getSystemService(android.os.storage.StorageManager.class).getStorageVolumes())
                if(k.equalsIgnoreCase(v.getUuid()))return v.getDescription(this);
            return getString(R.string.trash_sd);
        });
    }
    private String describe(Row r){return r.name+"\n"+volume(r.volume)+" · "+r.folder+" · "+bytes(r.size);}
    private void rows(int count,java.util.function.IntFunction<View> view){
        ListView list=new ListView(this);
        list.setAdapter(new BaseAdapter(){
            public int getCount(){return count;}
            public Object getItem(int i){return i;}
            public long getItemId(int i){return i;}
            public boolean isEnabled(int i){return false;}
            public boolean areAllItemsEnabled(){return false;}
            public View getView(int i,View old,ViewGroup parent){return view.apply(i);}
        });
        flex(root,list);
    }

    private void trash(List<Row> rows){
        page(R.string.trash_title);
        root.addView(label(getString(R.string.trash_about),14,MUTED));
        if(rows.isEmpty())root.addView(label(getString(R.string.trash_empty),16,MUTED));
        rows(rows.size(),i->{
            Row r=rows.get(i);
            LinearLayout line=row(this);
            String details=describe(r);
            if(r.generation<0||r.relinked)details+="\n"+getString(R.string.trash_unknown);
            if(r.expires>0)details+="\n"+getString(R.string.trash_until,
                android.text.format.DateFormat.getDateFormat(this).format(new Date(r.expires*1000)));
            flex(line,label(details,15,0xffffffff));
            if(r.generation>=0){
                Button action=button(this,R.string.trash_undo,()->undo(Collections.singletonList(r)));
                action.setContentDescription(getString(R.string.trash_undo)+" · "+r.name);
                line.addView(action);
            }
            return line;
        });
    }
    private void undo(List<Row> rows){
        confirm(new TrashPolicy(Collections.singletonList(new Group(null,rows)),false),false);
    }

    private void copies(List<List<Row>> groups){
        duplicateGroups=groups;
        page(R.string.dupes);
        if(groups.isEmpty()){root.addView(label(getString(R.string.dupes_empty),16,MUTED));return;}
        List<Row> files=new ArrayList<>();
        Map<Row,List<Row>> owners=new HashMap<>();
        for(List<Row> group:groups)for(Row r:group){files.add(r);owners.put(r,group);}
        TextView status=label("",14,MUTED);
        Button move=button(this,R.string.trash_move,()->{
            List<Group> plan=new ArrayList<>();
            for(List<Row> copies:groups){
                Group group=Group.selected(copies,selected);
                if(!group.targets.isEmpty())plan.add(group);
            }
            confirm(new TrashPolicy(plan,true),false);
        });
        Runnable update=()->{
            boolean all=groups.stream().anyMatch(g->g.stream().allMatch(r->selected.contains(r.key)));
            boolean tooMany=selected.size()>LIMIT;
            status.setText(all?getString(R.string.dupes_warn):tooMany?getString(R.string.trash_limit):
                getString(R.string.trash_count,selected.size()));
            move.setEnabled(!all&&!tooMany&&!selected.isEmpty());
            move.setAlpha(move.isEnabled()?1f:.45f);
        };
        rows(files.size(),i->{
            Row r=files.get(i);
            List<Row> group=owners.get(r);
            LinearLayout cell=column(this);
            if(group.get(0)==r){
                Button pick=button(this,R.string.dupes_keep,()->{
                    for(Row item:group)selected.add(item.key);
                    selected.remove(r.key);
                    update.run();
                    ListView list=(ListView)root.getChildAt(1);
                    ((BaseAdapter)list.getAdapter()).notifyDataSetChanged();
                });
                pick.setBackgroundColor(PANEL);
                cell.addView(pick);
            }
            CheckBox mark=new CheckBox(this);
            mark.setMinimumHeight(dp(this,56));
            mark.setText(describe(r));
            mark.setChecked(selected.contains(r.key));
            mark.setOnCheckedChangeListener((v,on)->{
                if(on)selected.add(r.key);else selected.remove(r.key);
                update.run();
            });
            cell.addView(mark);
            return cell;
        });
        root.addView(status);
        root.addView(move);
        update.run();
    }

    private void confirm(TrashPolicy plan,boolean changed){
        int action=plan.move?R.string.trash_move:R.string.trash_undo;
        page(action);
        reviewed=plan;
        if(changed)root.addView(label(getString(R.string.trash_changed),14,ACCENT));
        List<String> details=new ArrayList<>();
        long total=0;
        for(Group group:plan.groups){
            if(group.keep!=null)details.add(getString(R.string.dupes_left)+" · "+describe(group.keep));
            for(Row r:group.targets){
                if(r.relinked)details.add(getString(R.string.trash_unknown));
                details.add((group.keep==null?"":getString(action)+" · ")+describe(r));
                total+=r.size;
            }
        }
        root.addView(label(getString(R.string.trash_confirm,plan.targets.size(),bytes(total)),15,0xffffffff));
        if(plan.move)details.add(0,getString(R.string.trash_notice));
        rows(details.size(),i->label(details.get(i),14,MUTED));
        LinearLayout bar=row(this);
        bar.addView(button(this,R.string.action_cancel,this::onBackPressed));
        flex(bar,button(this,action,()->submit(plan)));
        root.addView(bar);
    }
    private void submit(TrashPolicy plan){
        if(plan!=reviewed || waiting || checking || work!=null)return;
        int code=TrashPolicy.begin(plan);
        if(code==0){Toast.makeText(this,R.string.trash_busy,Toast.LENGTH_SHORT).show();return;}
        active=plan;
        request=UUID.randomUUID().toString();
        String key=request;
        number=code;
        blocked=false;
        work(f->{
            TrashPolicy verified=plan.verified(f);
            if(verified!=plan)return verified;
            if(!f.journal.begin(key,code,plan)){blocked=true;return null;}
            // A commit may block. Verify the same descriptors and generations again afterwards.
            try{
                for(Group g:plan.groups){
                    if(g.keep!=null && !f.unchanged(g.keep))throw new IllegalStateException();
                    for(Row r:g.targets)if(!f.unchanged(r))throw new IllegalStateException();
                }
                return plan;
            }catch(RuntimeException e){
                f.journal.answer(key,code,false);
                throw e;
            }
        },verified->{
            if(verified!=plan){
                release();
                if(verified==null)declined(blocked?R.string.trash_pending:R.string.trash_changed);else confirm(verified,true);
                return;
            }
            ArrayList<Uri> uris=new ArrayList<>();
            for(Row r:plan.targets)uris.add(MediaFiles.uri(r));
            try{
                PendingIntent consent=MediaStore.createTrashRequest(getContentResolver(),uris,plan.move);
                waiting=true;
                startIntentSenderForResult(consent.getIntentSender(),code,null,0,0,0);
            }catch(Exception e){
                waiting=false;
                release();
                Context app=getApplicationContext();
                IO.execute(()->{
                    try{new TrashJournal(app).answer(key,code,false);}catch(Exception ignored){}
                });
                declined(R.string.trash_failed);
            }
        });
    }
    @Override protected void onActivityResult(int code,int result,Intent data){
        super.onActivityResult(code,result,data);
        if(!waiting || code!=number || (active!=null && !TrashPolicy.answer(active,code)))return;
        waiting=false;
        checking=true;
        page(R.string.storage_check);
        Context app=getApplicationContext();
        String key=request;
        IO.execute(()->{
            try{
                MediaFiles files=new MediaFiles(app,new CancellationSignal());
                TrashPolicy plan=files.journal.answer(key,code,result==RESULT_OK);
                MediaFiles.Result report=plan!=null && result==RESULT_OK?files.result(plan):null;
                if(report!=null && plan.move)stopMoved(app,report.done);
                runOnUiThread(()->report(plan,report));
            }catch(Exception e){
                runOnUiThread(()->report(null,null));
            }
        });
    }
    private void report(TrashPolicy plan,MediaFiles.Result report){
        release();
        checking=false;
        if(isDestroyed()||isFinishing())return;
        if(plan==null){message(R.string.library_load_failed);return;}
        if(report==null){declined(R.string.trash_cancelled);return;}
        duplicateGroups=null;
        selected.clear();
        page(R.string.trash_title);
        if(report.lost)root.addView(label(getString(R.string.dupes_lost),16,ACCENT));
        root.addView(label(getString(plan.move?R.string.trash_result:R.string.restore_result,
                report.done.size(),report.remaining,report.unknown),16,0xffffffff));
        if(!report.done.isEmpty()){
            setResult(RESULT_OK);
            if(plan.move)root.addView(button(this,R.string.trash_undo,()->undo(report.done)));
        }
        if(!report.changedPaths.isEmpty())rows(report.changedPaths.size(),i->
            label(getString(R.string.restore_path,report.changedPaths.get(i)),14,MUTED));
    }
}
