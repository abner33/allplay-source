package dev.abner.allplay;

import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.*;
import android.text.*;
import android.view.*;
import android.widget.*;
import java.util.*;
import static dev.abner.allplay.Ui.*;
import static dev.abner.allplay.LibraryRules.*;

public final class LibraryActivity extends Activity implements MpvController.StateListener {
    static final String PLAYER=".PLAYER";
    private final int[] tabs={R.string.tab_resume,R.string.tab_video,R.string.tab_audio,R.string.tab_folder};
    private final int[] empty={R.string.empty_resume,R.string.empty_video,R.string.empty_audio,R.string.empty_folder};
    private final Button[] buttons=new Button[4];
    private final Deque<String> stack=new ArrayDeque<>();
    private LinearLayout header,search,mini,body,placeholder,permissions;
    private Button now,toggle,move;
    private LinearLayout selection;
    private TextView selectedCount;
    private final Map<String,TrashPolicy.Row> selected=new LinkedHashMap<>();
    private EditText input;
    private CheckBox music;
    private boolean backToVideo,loadedRows,capturing;
    private volatile int captureId;
    private void returnVideo(boolean enabled){
        backToVideo=enabled;
        Prefs.apply(this,"backToVideo",enabled);
    }
    private static final String MUSIC_ONLY="musicOnly";
    private GridView list;
    private LinearLayout nav,panes;
    private HorizontalScrollView strip;
    private ScrollView rail;
    private WindowLayout.Size layout;
    private final Folds folds=new Folds();
    private LinearLayout root,footer;
    private HorizontalScrollView heading;
    private MediaRows adapter;
    private List<MediaItem> all=Collections.emptyList();
    private MpvController player;
    private CancellationSignal signal;
    private int tab=-1,sort;
    private volatile int filterId;
    private boolean descending,visible;
    private String reconnect;
    private static final int OPEN=1,TREE=2,ALLOW=3;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        AppMaintenance.start(this);
        if (saved!=null) {
            tab=saved.getInt("tab",-1);
            sort=saved.getInt("sort");
            descending=saved.getBoolean("desc");
            stack.addAll(saved.getStringArrayList("stack"));
        }
        root=column(this);
        root.setBackgroundColor(BG);
        setContentView(root);
        density=getResources().getDisplayMetrics().density;
        Ui.insets(this,root,null);
        Ui.back(this,this::onBackPressed);
        root.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->{
            if(r-l==or-ol && b-t==ob-ot)return;
            arrangeLibrary(v);
            closeDialogs();
        });
        header=row(this);
        header.setPadding(dp(this,14),0,dp(this,4),0);
        TextView title=text(this,24,0xfff5f7fb);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        title.setText(R.string.app_name);
        flex(header,title);
        header.addView(button(this,R.string.cd_search,()->searching(true)));
        header.addView(button(this,R.string.cd_sort,this::sortMenu));
        header.addView(button(this,R.string.cd_settings,()->startActivity(new Intent(this,SettingsActivity.class))));
        title.setSingleLine();
        title.setEllipsize(TextUtils.TruncateAt.END);
        heading=scroll(this,header);
        heading.setFillViewport(true);
        root.addView(heading,-1,-2);
        selection=row(this);
        selection.addView(button(this,R.string.cd_close,this::cancelSelection));
        selectedCount=text(this,16,ACCENT);
        selectedCount.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        flex(selection,selectedCount);
        selection.addView(button(this,R.string.trash_all,this::selectAll));
        selection.setVisibility(View.GONE);
        root.addView(selection,-1,-2);
        search=row(this);
        input=new EditText(this);
        input.setSingleLine();
        input.setHint(R.string.search_hint);
        input.setContentDescription(getText(R.string.search_hint));
        input.addTextChangedListener(new TextWatcher() {
            public void onTextChanged(CharSequence s,int a,int b,int n){filter();}
            public void beforeTextChanged(CharSequence s,int a,int b,int n){}
            public void afterTextChanged(Editable e){}
        });
        flex(search,input);
        search.addView(button(this,R.string.cd_close,()->searching(false)));
        search.setVisibility(View.GONE);
        root.addView(search,-1,-2);
        panes=row(this);
        flex(root,panes);
        strip=new HorizontalScrollView(this);
        rail=new ScrollView(this);
        nav=row(this);
        for(int i=0;i<4;i++){
            int index=i;
            buttons[i]=button(this,tabs[i],()->{
                stack.clear();
                returnVideo(false);
                tab=index;
                input.setText("");
                refresh();
            });
            nav.addView(buttons[i]);
        }
        strip.addView(nav);
        panes.addView(rail,dp(this,180),-1);
        rail.setVisibility(View.GONE);
        LinearLayout column=column(this);
        panes.addView(column,new LinearLayout.LayoutParams(0,-1,1));
        music=new CheckBox(this);
        music.setText(R.string.music_only);
        music.setMinHeight(dp(this,48));
        music.setMinimumHeight(dp(this,48));
        music.setPaddingRelative(0,0,dp(this,10),0);
        music.setTextSize(14);
        music.setOnClickListener(v->{
            Prefs.apply(this,MUSIC_ONLY,music.isChecked());
            if(music.isChecked())returnVideo(tab==MOVIE);
            else {tab=showAllTab(tab,backToVideo,loadedRows&&all.isEmpty(),false);returnVideo(false);}
            syncMusic();
            refresh();
        });
        LinearLayout bar=new LinearLayout(this){
            @Override protected void onMeasure(int w,int h){
                int required=0;
                for(Button b:buttons){
                    b.measure(0,0);
                    required+=b.getMeasuredWidth();
                }
                music.measure(0,0);
                boolean below=strip.getVisibility()==VISIBLE&&required+music.getMeasuredWidth()>MeasureSpec.getSize(w);
                int direction=below?VERTICAL:HORIZONTAL;
                if(getOrientation()!=direction || strip.getLayoutParams().width==-2){
                    setOrientation(direction);
                    strip.setLayoutParams(new LayoutParams(below?-1:0,-2,below?0:1));
                }
                super.onMeasure(w,h);
            }
        };
        bar.setGravity(Gravity.END|Gravity.CENTER_VERTICAL);
        bar.addView(strip,-2,-2);
        bar.addView(music,-2,-2);
        column.addView(bar,-1,-2);
        permissions=column(this);
        permissions.setBackgroundColor(PANEL);
        column.addView(permissions);
        body=column(this);
        flex(column,body);
        list=new GridView(this);
        list.setNumColumns(1);
        list.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        list.setClipToPadding(false);
        adapter=new MediaRows(list,this::menu);
        list.setAdapter(adapter);
        list.setOnItemClickListener((p,v,i,id)->{
            MediaItem item=adapter.getItem(i);
            if(capturing)return;
            if(!selected.isEmpty())toggleSelection(item);else open(item,false);
        });
        list.setOnItemLongClickListener((p,v,i,id)->{menu(adapter.getItem(i));return true;});
        flex(body,list);
        placeholder=column(this);
        placeholder.setGravity(Gravity.CENTER);
        flex(body,placeholder);
        footer=row(this);
        footer.setBackgroundColor(PANEL);
        footer.addView(button(this,R.string.action_open_file,()->startActivityForResult(MediaIntents.picker(),OPEN)));
        mini=row(this);
        now=button(this,R.string.lib_player,this::returnToPlayer);
        now.setSingleLine();
        now.setEllipsize(TextUtils.TruncateAt.END);
        flex(mini,now);
        toggle=button(this,R.string.cd_play_pause,()->{ if(player!=null)player.togglePause(); });
        mini.addView(toggle);
        flex(footer,mini);
        footer.setMinimumHeight(dp(this,56));
        footer.getChildAt(0).setLayoutParams(new LinearLayout.LayoutParams(0,-2,1));
        root.addView(footer,-1,-2);
        move=button(this,R.string.trash_move,()->StorageActivity.move(this,selected.values()));
        move.setVisibility(View.GONE);
        root.addView(move,-1,-2);
        if(saved==null) route(getIntent());
    }

    private void arrangeLibrary(View v){
        if(v.getWidth()==0 || v.getHeight()==0)return;
        WindowLayout.Size next=Ui.size(v);
        if(next==layout && folds.hinge==null){columns();return;}
        layout=next;
        android.graphics.Rect hinge=folds.hinge;
        boolean vertical=hinge!=null && hinge.height()>hinge.width();
        boolean wide=vertical || next==WindowLayout.Size.EXPANDED;
        int left=vertical?Math.max(0,hinge.left-v.getPaddingLeft()):dp(this,180);
        int right=vertical?Math.max(0,hinge.right-v.getPaddingLeft()):0;
        LinearLayout.LayoutParams leftPane=new LinearLayout.LayoutParams(left,-1);
        leftPane.rightMargin=Math.max(0,right-left);
        rail.setLayoutParams(leftPane);
        for(View bar:new View[]{heading,search,footer,selection,move}){
            LinearLayout.LayoutParams p=(LinearLayout.LayoutParams)bar.getLayoutParams();
            p.leftMargin=right;
            p.topMargin=0;
            bar.setLayoutParams(p);
        }
        if(hinge!=null && !vertical && hinge.top>0 && hinge.bottom<v.getHeight()){
            int lower=Math.max(0,v.getHeight()-v.getPaddingBottom()-hinge.bottom);
            int height=Math.min(dp(this,110),lower);
            LinearLayout.LayoutParams bottom=new LinearLayout.LayoutParams(-1,height);
            bottom.topMargin=lower-height+hinge.height();
            footer.setLayoutParams(bottom);
        }else footer.getLayoutParams().height=-2;
        ((ViewGroup)nav.getParent()).removeView(nav);
        nav.setOrientation(wide?LinearLayout.VERTICAL:LinearLayout.HORIZONTAL);
        strip.setVisibility(wide?View.GONE:View.VISIBLE);
        rail.setVisibility(wide?View.VISIBLE:View.GONE);
        if(wide)rail.addView(nav,-1,-2);else strip.addView(nav);
        if(vertical)list.setNumColumns(1);else columns();
    }
    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt("tab",tab);
        out.putInt("sort",sort);
        out.putBoolean("desc",descending);
        out.putStringArrayList("stack",new ArrayList<>(stack));
    }
    @Override protected void onNewIntent(Intent intent) {super.onNewIntent(intent);route(intent);}
    private void route(Intent intent) {
        if((getPackageName()+PLAYER).equals(intent.getAction()) && MpvController.peek()!=null) returnToPlayer();
    }
    private void returnToPlayer() { startActivity(new Intent(this,MainActivity.class)); }
    private void syncMusic(){
        boolean only=getSharedPreferences(Prefs.FILE,0).getBoolean(MUSIC_ONLY,false);
        backToVideo=only&&getSharedPreferences(Prefs.FILE,0).getBoolean("backToVideo",false);
        music.setChecked(only);
        music.setTextColor(only?ACCENT:MUTED);
        buttons[MOVIE].setVisibility(only?View.GONE:View.VISIBLE);
        if(only&&tab==MOVIE)tab=AUDIO;
    }
    @Override protected void onStart(){
        super.onStart();
        if(Build.VERSION.SDK_INT>=30)StorageActivity.reconcile(getApplicationContext());
        folds.start(this,()->{
            layout=null;
            closeDialogs();
            arrangeLibrary(root);
        });
        layout=null;
        arrangeLibrary(root);
        visible=true;
        syncMusic();
        adapter.active(true);
        player=MpvController.peek();
        mini.setVisibility(View.GONE);
        if(player!=null){player.addStateListener(this);onState(player.getState());}
        refresh();
    }
    @Override protected void onStop(){
        folds.stop();
        visible=false;filterId++;
        captureId++;
        if(capturing){capturing=false;selectionChanged();}
        NativeCore.cancel(signal);
        adapter.active(false);
        if(player!=null) player.removeStateListener(this);
        super.onStop();
    }
    @Override protected void onDestroy(){adapter.close();super.onDestroy();}
    public void onClosed(){mini.setVisibility(View.GONE);player=null;}
    public void onState(PlayerState s) {
        boolean show=!s.idle && s.playlistCount>0;
        mini.setVisibility(show?View.VISIBLE:View.GONE);
        if(!show)return;
        String title=s.item!=null?s.item.name:s.mediaTitle;
        now.setText(title==null || title.startsWith("allplay://")?getString(R.string.lib_now):title);
        now.setContentDescription(now.getText());
        toggle.setVisibility(s.audioOnly?View.VISIBLE:View.GONE);
        toggle.setText(s.paused||s.eofReached?R.string.notif_play:R.string.notif_pause);
        toggle.setContentDescription(toggle.getText());
    }

    private void searching(boolean show) {
        search.setVisibility(show?View.VISIBLE:View.GONE);
        header.setVisibility(show?View.GONE:View.VISIBLE);
        if (show) {
            input.requestFocus();
            input.post(()->getSystemService(android.view.inputmethod.InputMethodManager.class).showSoftInput(input,0));
        } else {
            input.setText("");
            getSystemService(android.view.inputmethod.InputMethodManager.class).hideSoftInputFromWindow(input.getWindowToken(),0);
        }
    }
    @Override public void onBackPressed() {
        if(capturing||!selected.isEmpty())cancelSelection();
        else if(search.isShown()) searching(false);
        else if(!stack.isEmpty()){stack.pop();refresh();}
        else finish();
    }

    private float density;
    private AlertDialog prompt;
    private Dialog sortSheet;
    WindowLayout.Panes dialogPanes(){
        android.graphics.Rect h=folds.hinge;
        return h==null?null:WindowLayout.panes(root.getWidth(),root.getHeight(),h.left,h.top,h.right,h.bottom,true,false);
    }
    private void columns(){
        int available=root.getWidth()-root.getPaddingLeft()-root.getPaddingRight();
        if(rail.getVisibility()==View.VISIBLE)available-=rail.getLayoutParams().width;
        int max=layout==WindowLayout.Size.COMPACT?1:layout==WindowLayout.Size.EXPANDED?3:2;
        list.setNumColumns(Math.min(max,Math.max(1,available/dp(this,216))));
    }
    private void closeDialogs(){
        if(sortSheet!=null)sortSheet.dismiss();
        if(prompt!=null)prompt.dismiss();
    }
    @Override public void onConfigurationChanged(android.content.res.Configuration c){
        super.onConfigurationChanged(c);
        closeDialogs();
        density=Ui.rescale(root,density);
        layout=null;
        arrangeLibrary(root);
    }
    private void sortMenu() {
        Dialog sheet=new Dialog(this,android.R.style.Theme_Material_Dialog_NoActionBar);
        LinearLayout panel=column(this);
        int inset=dp(this,14);
        panel.setPadding(inset,0,inset,inset);
        sheet.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(PANEL));
        int[] labels={R.string.sort_name,R.string.sort_recent,R.string.sort_duration,R.string.sort_size};
        for(int i=0;i<labels.length;i++) {
            int index=i;
            Button b=button(this,labels[i],()->{sort=index;sheet.dismiss();filter();});
            if (i==sort) b.setBackgroundColor(0xff243d59);
            panel.addView(b,-1,-2);
        }
        panel.addView(button(this,descending?R.string.sort_asc:R.string.sort_desc,()->{
            descending=!descending;sheet.dismiss();filter();
        }),-1,-2);
        ScrollView scroll=new ScrollView(this);
        scroll.addView(panel);
        sheet.setContentView(scroll);
        sortSheet=sheet;
        sheet.setOnDismissListener(d->{if(sortSheet==sheet)sortSheet=null;});
        sheet.show();
        bottom(sheet,this,0,.5f);
    }

    private void filter() {
        int ticket=++filterId;
        String needle=input.getText().toString().toLowerCase(Locale.ROOT);
        List<MediaItem> source=all;
        int by=sort;
        boolean reverse=descending,only=music.isChecked();
        MediaCatalog.FILTER.execute(()->{
            if(ticket!=filterId)return;
            ArrayList<MediaItem> matches=new ArrayList<>();
            int hidden=0;
            for(MediaItem item:source) if(item.name.toLowerCase(Locale.ROOT).contains(needle)){
                if(visibleKind(item.kind,only))matches.add(item);
                else if(visibleKind(item.kind,false))hidden++;
            }
            int count=hidden;
            if(ticket!=filterId)return;
            List<MediaItem> ordered=MediaCatalog.sort(matches,by,reverse);
            runOnUiThread(()->{
                if(!visible || ticket!=filterId || tab<0)return;
                if(!selected.isEmpty()){
                    Set<String> visibleItems=new HashSet<>();
                    for(MediaItem item:ordered){
                        TrashPolicy.Row before=selected.get(item.url);
                        if(before!=null && before.name.equals(item.name)&&before.kind==item.kind&&before.size==item.size
                            && (item.generation<0 || (before.generation==item.generation && before.version.equals(item.volumeVersion))))
                            visibleItems.add(item.url);
                    }
                    selected.keySet().retainAll(visibleItems);
                    selectionChanged();
                }
                adapter.set(ordered,only);
                if(ordered.isEmpty()){
                    switch(emptyState(!needle.isEmpty(),count>0,only&&tab==0)){
                        case NO_MUSIC_MATCH:message(R.string.music_none,false,count);break;
                        case NO_MATCH:message(R.string.search_none,false);break;
                        case SHORT_MUSIC:message(R.string.music_resume,false,count);break;
                        case HIDDEN:message(R.string.music_hidden,false,count);break;
                        default:message(empty[tab],false);
                    }
                }
                else {placeholder.setVisibility(View.GONE);list.setVisibility(View.VISIBLE);}
            });
        });
    }

    private void message(int label,boolean retry){message(label,retry,0);}
    private void message(int label,boolean retry,int hidden){
        list.setVisibility(View.GONE);
        placeholder.setVisibility(View.VISIBLE);
        placeholder.removeAllViews();
        ImageView icon=new ImageView(this);
        icon.setImageResource(tab==3?R.drawable.ic_folder:android.R.drawable.ic_menu_slideshow);
        placeholder.addView(icon,dp(this,52),dp(this,52));
        TextView t=text(this,16,MUTED);t.setText(getString(label,hidden));t.setGravity(Gravity.CENTER);
        t.setMinimumHeight(dp(this,56));
        placeholder.addView(t,-1,-2);
        if(retry) placeholder.addView(button(this,R.string.action_retry,this::refresh));
        else {
            boolean showAll=hidden>0 || label==R.string.music_resume || label==R.string.empty_audio&&music.isChecked();
            if(showAll)placeholder.addView(button(this,R.string.show_all,()->{
                tab=showAllTab(tab,false,false,true);
                music.performClick();
            }));
            if((!showAll || label==R.string.empty_audio) && label!=R.string.search_none
                    && label!=R.string.lib_loading && permissions.getChildCount()==0)
                placeholder.addView(button(this,R.string.action_add_folder,()->addFolder(null)));
        }
    }

    private boolean granted(String p) {return checkSelfPermission(p)==PackageManager.PERMISSION_GRANTED;}
    private boolean banner(){
        permissions.removeAllViews();
        if(tab==3) {
            LinearLayout bar=row(this);
            if(!stack.isEmpty()) bar.addView(button(this,R.string.lib_up,this::onBackPressed));
            bar.addView(button(this,R.string.action_add_folder,()->addFolder(null)));
            permissions.addView(bar);
            return true;
        }
        if(tab!=MOVIE && tab!=AUDIO) return true;
        String perm=Build.VERSION.SDK_INT<33?"android.permission.READ_EXTERNAL_STORAGE":
                tab==MOVIE?"android.permission.READ_MEDIA_VIDEO":"android.permission.READ_MEDIA_AUDIO";
        if(granted(perm))return true;
        String selected="android.permission.READ_MEDIA_VISUAL_USER_SELECTED";
        boolean partial=Build.VERSION.SDK_INT>=34 && tab==MOVIE && granted(selected);
        TextView info=text(this,14,MUTED);
        info.setText(partial?R.string.perm_partial_banner:R.string.perm_denied_desc);
        info.setPadding(dp(this,14),dp(this,8),dp(this,14),0);
        permissions.addView(info);
        LinearLayout bar=row(this);
        Button allow=button(this,partial?R.string.action_select_more:R.string.action_allow_perm,()->{
            String[] request=Build.VERSION.SDK_INT>=34 && tab==MOVIE?new String[]{perm,selected}:new String[]{perm};
            requestPermissions(request,ALLOW);
        });
        allow.setBackground(round(this,ACCENT,12));
        allow.setTextColor(0xff0e0e12);
        bar.addView(allow);
        bar.addView(button(this,R.string.action_add_folder,()->addFolder(null)));
        permissions.addView(bar);
        return partial;
    }

    private void resumeRows(CancellationSignal request,List<MediaItem> items){
        if(Build.VERSION.SDK_INT<30 || items==null || items.isEmpty()){
            showRows(items);
            return;
        }
        MediaCatalog.IO.execute(()->{
            try{
                MediaFiles f=new MediaFiles(getApplicationContext(),request);
                items.removeIf(item->f.inTrash(Uri.parse(item.url)));
            }catch(android.os.OperationCanceledException ignored){return;}
            runOnUiThread(()->{if(visible&&request==signal)showRows(items);});
        });
    }
    private void refresh() {
        if(capturing){captureId++;capturing=false;selectionChanged();}
        NativeCore.cancel(signal);
        CancellationSignal request=new CancellationSignal();
        signal=request;
        loadedRows=false;
        all=Collections.emptyList();
        filterId++;
        move.setEnabled(false);
        message(R.string.lib_loading,false);
        if (tab<=0) {
            ResumeStore.list(getApplicationContext(),rows->runOnUiThread(()->{
                if (!visible || request!=signal) return;
                if(tab<0){
                    boolean only=music.isChecked();
                    tab=rows==null?0:initialTab(only,rows.stream().anyMatch(item->visibleKind(item.kind,only)));
                    if(tab!=0){refresh();return;}
                }
                markTab();
                banner();
                resumeRows(request,rows);
            }));
            return;
        }
        markTab();
        if (!banner()) {message(R.string.perm_denied_title,false);return;}
        int mode=tab;
        String parent=stack.peek();
        MediaCatalog.IO.execute(()->{
            MediaCatalog catalog=new MediaCatalog(this,request);
            try {
                List<MediaItem> items=mode!=3?catalog.media(mode):parent==null?catalog.folders():catalog.children(Uri.parse(parent));
                items.removeIf(item->item.kind==SUBTITLE);
                runOnUiThread(()->{if(visible && request==signal)showRows(items);});
            } catch(RuntimeException e) {
                runOnUiThread(()->{if(visible && request==signal)message(R.string.library_load_failed,true);});
            }
        });
    }

    private void markTab(){
        for(int i=0;i<4;i++) {
            buttons[i].setSelected(i==tab);
            buttons[i].setBackground(round(this,i==tab?0xff243d59:0x00000000,16));
            buttons[i].setTextColor(i==tab?ACCENT:MUTED);
        }
    }
    private void showRows(List<MediaItem> rows) {
        if(rows==null){message(R.string.library_load_failed,true);return;}
        loadedRows=true;
        all=rows;
        filter();
    }
    private void open(MediaItem item,boolean restart) {
        if(item.needsPermission){startActivityForResult(MediaIntents.picker(),OPEN);return;}
        if(item.kind==DIRECTORY) {
            if(item.size<0){menu(item);return;}
            stack.push(item.url);
            input.setText("");
            refresh();
        } else {
            startActivity(MainActivity.fromLibrary(this,item,restart));
        }
    }

    private void cancelSelection(){captureId++;capturing=false;selected.clear();selectionChanged();}
    private static boolean selectable(MediaItem item){
        return Build.VERSION.SDK_INT>=30 && (item.kind==MOVIE || item.kind==AUDIO)
            && item.url.startsWith("content:");
    }
    private void toggleSelection(MediaItem item){
        if(!selectable(item)){
            Toast.makeText(this,item.kind==DIRECTORY?R.string.trash_folder:R.string.trash_no,Toast.LENGTH_SHORT).show();
            return;
        }
        if(selected.remove(item.url)==null){
            if(selected.size()>=TrashPolicy.LIMIT){
                Toast.makeText(this,R.string.trash_limit,Toast.LENGTH_SHORT).show();
                return;
            }
            capture(Collections.singletonList(item),false);
            return;
        }
        selectionChanged();
    }
    private void selectAll(){
        if(!list.isShown())return;
        Map<String,MediaItem> visibleRows=new LinkedHashMap<>();
        for(int i=0;i<adapter.getCount();i++){
            MediaItem item=adapter.getItem(i);
            if(selectable(item))visibleRows.put(item.url,item);
        }
        if(visibleRows.size()>TrashPolicy.LIMIT){
            Toast.makeText(this,R.string.trash_limit,Toast.LENGTH_SHORT).show();
            return;
        }
        capture(new ArrayList<>(visibleRows.values()),false);
    }
    private void capture(List<MediaItem> items,boolean single){
        if(capturing)return;
        int id=++captureId;
        capturing=true;
        selectionChanged();
        CancellationSignal request=signal;
        boolean fromMedia=tab==AUDIO || tab==MOVIE;
        MediaCatalog.IO.execute(()->{
            if(request.isCanceled()||captureId!=id)return;
            MediaFiles f=new MediaFiles(getApplicationContext(),request);
            Map<String,TrashPolicy.Row> accepted=new LinkedHashMap<>();
            try{
                for(MediaItem item:items){
                    if(captureId!=id)return;
                    TrashPolicy.Row r=f.capture(item,fromMedia);
                    if(r!=null)accepted.put(item.url,r);
                }
            }catch(android.os.OperationCanceledException e){return;}
            runOnUiThread(()->{
                if(!visible || request!=signal || request.isCanceled() || captureId!=id)return;
                capturing=false;
                if(accepted.size()!=items.size())Toast.makeText(this,R.string.trash_no,Toast.LENGTH_SHORT).show();
                if(single){selectionChanged();StorageActivity.move(this,accepted.values());return;}
                for(Map.Entry<String,TrashPolicy.Row> e:accepted.entrySet()){
                    if(selected.size()>=TrashPolicy.LIMIT)break;
                    selected.putIfAbsent(e.getKey(),e.getValue());
                }
                selectionChanged();
            });
        });
    }
    private void selectionChanged(){
        boolean selecting=capturing||!selected.isEmpty();
        selectedCount.setText(capturing?getString(R.string.storage_check):getString(R.string.trash_count,selected.size()));
        selection.setVisibility(selecting?View.VISIBLE:View.GONE);
        move.setVisibility(selection.getVisibility());
        move.setEnabled(!capturing && !selected.isEmpty());
        heading.setVisibility(selecting?View.GONE:View.VISIBLE);
        search.setVisibility(search.getVisibility()==View.GONE?View.GONE:selecting?View.INVISIBLE:View.VISIBLE);
        input.setEnabled(!selecting);
        if(selecting){
            input.clearFocus();
            getSystemService(android.view.inputmethod.InputMethodManager.class).hideSoftInputFromWindow(input.getWindowToken(),0);
        }
        permissions.setVisibility(selecting?View.GONE:View.VISIBLE);
        footer.setVisibility(selecting?View.GONE:View.VISIBLE);
        for(Button b:buttons)b.setEnabled(!selecting);
        music.setEnabled(!selecting);
        adapter.selection(selected.keySet());
    }
    private void menu(MediaItem item) {
        if(capturing)return;
        if(!selected.isEmpty()){toggleSelection(item);return;}
        PlayerState target=player==null?null:player.getState();
        ArrayList<String> labels=new ArrayList<>();
        ArrayList<Runnable> actions=new ArrayList<>();
        if(item.kind==DIRECTORY && stack.isEmpty()) {
            labels.add(getString(R.string.folder_reconnect));actions.add(()->addFolder(item.url));
            labels.add(getString(R.string.folder_remove));actions.add(()->register(null,item.url));
        } else if(item.kind!=DIRECTORY) {
            labels.add(getString(R.string.ctx_play_start));actions.add(()->open(item,true));
            if(player!=null && player.hasMediaLoaded()) {
                labels.add(getString(R.string.ctx_enqueue));
                actions.add(()->{
                    if(player!=null && player.accepts(target)){
                        player.enqueue(item.url);
                        Toast.makeText(this,R.string.lib_queued,Toast.LENGTH_SHORT).show();
                    }
                });
            }
            if(item.historyKey!=null) {
                labels.add(getString(R.string.ctx_clear_resume));
                actions.add(()->{ResumeStore.clear(item.historyKey);refresh();});
            }
        }
        labels.add(getString(R.string.ctx_file_info));
        actions.add(()->{prompt=new AlertDialog.Builder(this).setTitle(item.name)
                .setMessage(getString(R.string.lib_info,item.url,item.mime,
                        item.size<0?"":android.text.format.Formatter.formatFileSize(this,item.size)))
                .setPositiveButton(R.string.cd_close,null).show();Ui.fitDialog(this,prompt);});
            if(selectable(item)){
                labels.add(getString(R.string.trash_select));actions.add(()->toggleSelection(item));
                labels.add(getString(R.string.trash_move));actions.add(()->capture(Collections.singletonList(item),true));
            }
        prompt=new AlertDialog.Builder(this).setTitle(item.name).setItems(labels.toArray(new String[0]),
                (dialog,i)->actions.get(i).run()).show();
        Ui.fitDialog(this,prompt);
    }

    private void addFolder(String old) {
        reconnect=old;
        prompt=new AlertDialog.Builder(this).setMessage(R.string.folder_restricted_hint)
                .setPositiveButton(R.string.action_add_folder,(d,i)->startActivityForResult(
                        new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                                |Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION|Intent.FLAG_GRANT_PREFIX_URI_PERMISSION),TREE))
                .setNegativeButton(R.string.action_cancel,null).show();
        Ui.fitDialog(this,prompt);
    }

    private void register(Uri uri,String old) {
        ResumeStore.folderTask(uri,()->{
            try{
                MediaCatalog.register(getApplicationContext(),uri,old);
                runOnUiThread(()->{if(!isDestroyed()){tab=3;stack.clear();refresh();}});
            } catch(RuntimeException e) {
                runOnUiThread(()->Toast.makeText(this,R.string.lib_folder_error,Toast.LENGTH_LONG).show());
            }
        });
    }
    @Override public void onRequestPermissionsResult(int code,String[] permissions,int[] grants){
        super.onRequestPermissionsResult(code,permissions,grants);
        if(code==ALLOW) refresh();
    }
    @Override protected void onActivityResult(int code,int result,Intent data){
        super.onActivityResult(code,result,data);
        if(code==StorageActivity.REVIEW){
            if(result==RESULT_OK)cancelSelection();
            return;
        }
        if(result!=RESULT_OK || data==null)return;
        if(code==TREE && data.getData()!=null) register(data.getData(),reconnect);
        if(code==OPEN) {
            Intent play=new Intent(this,MainActivity.class).setAction(Intent.ACTION_SEND_MULTIPLE);
            play.setData(data.getData());
            play.setClipData(data.getClipData());
            play.addFlags(data.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION));
            startActivity(play);
        }
    }
}
