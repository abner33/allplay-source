package dev.abner.allplay;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.method.LinkMovementMethod;
import android.text.style.URLSpan;
import android.widget.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import org.json.*;

public final class LicenseActivity extends Activity {
    private static void source(SpannableStringBuilder text, String url) {
        text.append('\n').append(url, new URLSpan(url), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    private String read(String file) throws IOException {
        try (InputStream in=getAssets().open("licenses/"+file);
             Reader reader=new InputStreamReader(in,StandardCharsets.UTF_8)) {
            StringBuilder text=new StringBuilder();
            char[] buf=new char[4096];
            int n;
            while((n=reader.read(buf))!=-1)text.append(buf,0,n);
            return text.toString();
        }
    }

    @Override protected void onCreate(Bundle state){
        super.onCreate(state);
        LinearLayout page=Ui.column(this);
        page.setBackgroundColor(Ui.BG);
        page.addView(Ui.button(this,R.string.cd_back,this::finish));
        ScrollView scroll=new ScrollView(this);
        scroll.setId(android.R.id.list);
        LinearLayout content=Ui.column(this);
        int pad=Ui.dp(this,16);
        content.setPadding(pad,0,pad,pad);
        scroll.addView(content);
        Ui.flex(page,scroll);
        setContentView(page);
        Ui.insets(this,page,null);
        Ui.back(this,this::finish);
        TextView heading=Ui.text(this,22,0xffffffff);
        heading.setText(R.string.licenses);
        content.addView(heading);
        TextView text=Ui.text(this,15,0xffdddddd);
        text.setTextIsSelectable(true);
        text.setLinkTextColor(Ui.ACCENT);
        text.setMovementMethod(LinkMovementMethod.getInstance());
        text.setPadding(0,pad,0,pad);
        content.addView(text);
        try{
            JSONObject engine=new JSONObject(read("engine.json"));
            JSONArray items=engine.getJSONArray("components");
            JSONArray rust=new JSONArray(read("rust.json"));
            for(int i=0;i<rust.length();i++)items.put(rust.getJSONObject(i));
            String language=getResources().getConfiguration().getLocales().get(0).getLanguage();
            int selected=getIntent().getIntExtra("license",-1);
            if(selected>=0){
                JSONObject item=items.getJSONObject(selected);
                heading.setText(item.getString("name"));
                SpannableStringBuilder notice=new SpannableStringBuilder(item.getString("license"));
                source(notice,item.getString("source"));
                JSONObject credit=item.optJSONObject("credit");
                if(credit!=null)notice.append("\n\n").append(credit.optString(language,credit.getString("en")))
                        .append("\n").append(item.getString("copyright"));
                JSONArray files=item.getJSONArray("files");
                for(int i=0;i<files.length();i++)notice.append("\n\n").append(read(files.getString(i)));
                text.setText(notice);
                return;
            }
            JSONObject notice=engine.getJSONObject("notice");
            JSONObject app=items.getJSONObject(0);
            SpannableStringBuilder intro=new SpannableStringBuilder(app.getString("name")+" · "+app.getString("license"));
            source(intro,app.getString("source"));
            intro.append("\n\n").append(notice.optString(language,notice.getString("en")));
            source(intro,engine.getString("source"));
            text.setText(intro);
            for(int i=0;i<items.length();i++){
                int index=i;
                JSONObject item=items.getJSONObject(i);
                Button row=Ui.button(this,R.string.licenses,()->startActivity(
                        new Intent(this,LicenseActivity.class).putExtra("license",index)));
                Ui.label(row,item.getString("name")+"\n"+item.getString("license"));
                row.setGravity(android.view.Gravity.START|android.view.Gravity.CENTER_VERTICAL);
                content.addView(row,-1,-2);
            }
        }catch(IOException|JSONException e){text.setText(R.string.license_error);}
    }
}
