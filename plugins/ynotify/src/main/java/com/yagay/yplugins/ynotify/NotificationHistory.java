package com.yagay.yplugins.ynotify;

import android.content.ContentValues;
import android.content.Context;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import com.yagay.common.services.YAndroidSecretBox;
import com.yagay.common.services.hosted.YHostedNotificationFeed;
import org.json.JSONObject;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Local history with per-event authenticated encryption using Common's Android Keystore.
 * Package, timestamps and event kind are index metadata; notification content is never plaintext on disk. */
final class NotificationHistory extends SQLiteOpenHelper {
    record Row(long id,String pkg,long time,String event,String category,boolean redacted,String title,String text){}
    private final YAndroidSecretBox crypto=new YAndroidSecretBox("hosted.ynotify");
    NotificationHistory(Context app){super(app,"hosted_ynotify.db",null,1);}
    @Override public void onCreate(SQLiteDatabase db){
        db.execSQL("CREATE TABLE events(id INTEGER PRIMARY KEY AUTOINCREMENT,pkg TEXT NOT NULL,notification_key TEXT NOT NULL,posted INTEGER NOT NULL,observed INTEGER NOT NULL,event TEXT NOT NULL,category TEXT NOT NULL,redacted INTEGER NOT NULL,scope TEXT NOT NULL,content BLOB NOT NULL)");
        db.execSQL("CREATE INDEX events_time ON events(observed DESC)");
        db.execSQL("CREATE INDEX events_package ON events(pkg,observed DESC)");
    }
    @Override public void onUpgrade(SQLiteDatabase db,int oldVersion,int newVersion){throw new IllegalStateException("migration required");}
    synchronized void add(YHostedNotificationFeed.Entry e,int retention)throws Exception{
        var db=getWritableDatabase();
        db.setMaximumSize(128L*1024*1024);
        String scope=UUID.randomUUID().toString();
        byte[] secret=crypto.encrypt(scope,new JSONObject().put("title",e.title()).put("text",e.text()).toString().getBytes(StandardCharsets.UTF_8));
        ContentValues v=new ContentValues();
        v.put("pkg",e.packageName());v.put("notification_key",e.keyDigest());v.put("posted",e.postedAt());v.put("observed",e.observedAt());
        v.put("event",e.event());v.put("category",e.category());v.put("redacted",e.redacted()?1:0);v.put("scope",scope);v.put("content",secret);
        db.insertOrThrow("events",null,v);
        prune(retention);
    }
    synchronized void prune(int retention){
        if(retention>0)getWritableDatabase().delete("events","observed < ?",new String[]{Long.toString(System.currentTimeMillis()-retention*86400000L)});
    }
    synchronized List<Row> latest(String filter,String packageFilter,int page)throws Exception{
        List<Row> out=new ArrayList<>();
        String query=filter.toLowerCase(Locale.ROOT);
        String selection=packageFilter.isEmpty()?null:"pkg = ?";
        String[] args=packageFilter.isEmpty()?null:new String[]{packageFilter};
        var db=getReadableDatabase();
        try(var c=db.query("events",new String[]{"id","pkg","observed","event","category","redacted","scope","content"},selection,args,null,null,"observed DESC,id DESC",Math.max(0,(long)page*300)+",300")){
            while(c.moveToNext()&&out.size()<300){
                String title="",text="";
                try{
                    var payload=new JSONObject(new String(crypto.decrypt(c.getString(6),c.getBlob(7)),StandardCharsets.UTF_8));
                    title=payload.optString("title","");text=payload.optString("text","");
                }catch(java.security.GeneralSecurityException bad){title="[Encrypted content unavailable]";}
                Row row=new Row(c.getLong(0),c.getString(1),c.getLong(2),c.getString(3),c.getString(4),c.getInt(5)!=0,title,text);
                if(query.isEmpty()||(row.pkg()+" "+row.title()+" "+row.text()+" "+row.category()).toLowerCase(Locale.ROOT).contains(query))out.add(row);
            }
        }
        return out;
    }
    synchronized void clear(){getWritableDatabase().delete("events",null,null);}
}
