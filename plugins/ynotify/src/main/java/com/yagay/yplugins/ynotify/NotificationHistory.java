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
    record Row(long id,String pkg,long time,String event,String category,boolean redacted,String title,String text,String kind,
               String channel,boolean ongoing,long postedAt,String keyDigest){}
    private final YAndroidSecretBox crypto=new YAndroidSecretBox("hosted.ynotify");
    private final Context app;
    NotificationHistory(Context app){super(app,"hosted_ynotify.db",null,1);this.app=app;}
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
        byte[] secret=crypto.encrypt(scope,new JSONObject().put("title",e.title()).put("text",e.text())
            .put("channel",e.channel()).put("ongoing",e.ongoing()).put("posted",e.postedAt()).put("observed",e.observedAt())
            .put("keyDigest",e.keyDigest()).toString().getBytes(StandardCharsets.UTF_8));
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
        return latest(filter,packageFilter,page,0L,"");
    }
    synchronized List<Row> latest(String filter,String packageFilter,int page,long sinceMs,String eventFilter)throws Exception{
        return latest(filter,packageFilter,page,sinceMs,eventFilter,"all");
    }
    /** Global search/filter across history: decrypts bounded rows and paginates after filtering. */
    synchronized List<Row> latest(String filter,String packageFilter,int page,long sinceMs,String eventFilter,String kindFilter)throws Exception{
        List<Row> out=new ArrayList<>();
        String query=filter==null?"":filter.toLowerCase(Locale.ROOT);
        boolean kindAll=NotificationKind.matches(kindFilter,"all");
        boolean globalScan=!query.isEmpty()||!kindAll;
        StringBuilder where=new StringBuilder();
        List<String> argList=new ArrayList<>();
        if(!packageFilter.isEmpty()){where.append("pkg = ?");argList.add(packageFilter);}
        if(sinceMs>0){if(where.length()>0)where.append(" AND ");where.append("observed >= ?");argList.add(Long.toString(sinceMs));}
        if("posted".equals(eventFilter)||"removed".equals(eventFilter)){
            if(where.length()>0)where.append(" AND ");where.append("event = ?");argList.add(eventFilter);
        }else if("ui".equals(eventFilter)){
            if(where.length()>0)where.append(" AND ");where.append("event NOT IN ('posted','removed')");
        }
        String selection=where.length()==0?null:where.toString();
        String[] args=argList.isEmpty()?null:argList.toArray(new String[0]);
        var db=getReadableDatabase();
        int skip=Math.max(0,page*300);
        String limitClause=globalScan?"5000":(skip+",300");
        try(var c=db.query("events",new String[]{"id","pkg","observed","event","category","redacted","scope","content"},selection,args,null,null,"observed DESC,id DESC",limitClause)){
            int matched=0;
            while(c.moveToNext()){
                String title="",text="",channel="",keyDigest="";
                long posted=c.getLong(2);
                boolean ongoing=false;
                try{
                    var payload=new JSONObject(new String(crypto.decrypt(c.getString(6),c.getBlob(7)),StandardCharsets.UTF_8));
                    title=payload.optString("title","");text=payload.optString("text","");
                    channel=payload.optString("channel","");keyDigest=payload.optString("keyDigest","");
                    ongoing=payload.optBoolean("ongoing",false);posted=payload.optLong("posted",c.getLong(2));
                }catch(java.security.GeneralSecurityException bad){title="[Encrypted content unavailable]";}
                boolean redacted=c.getInt(5)!=0;
                String event=c.getString(3),category=c.getString(4);
                String kind=NotificationKind.classify(category,ongoing,redacted,event);
                Row row=new Row(c.getLong(0),c.getString(1),c.getLong(2),event,category,redacted,title,text,kind,
                    channel,ongoing,posted,keyDigest);
                if(!NotificationKind.matches(kindFilter,kind))continue;
                if(!query.isEmpty()&&!(row.pkg()+" "+row.title()+" "+row.text()+" "+row.category()+" "+row.kind()+" "+row.channel()).toLowerCase(Locale.ROOT).contains(query))continue;
                if(globalScan){if(matched++<skip)continue;}
                out.add(row);
                if(out.size()>=300)break;
            }
        }
        return out;
    }
    /** Bounded export of decrypted rows for a user-requested JSON backup. */
    synchronized List<Row> exportRows(int limit)throws Exception{
        List<Row> out=new ArrayList<>();
        try(var c=getReadableDatabase().query("events",new String[]{"id","pkg","observed","event","category","redacted","scope","content"},null,null,null,null,"observed DESC,id DESC",Integer.toString(Math.max(1,Math.min(limit,5000))))){
            while(c.moveToNext()){
                String title="",text="",channel="",keyDigest="";
                long posted=c.getLong(2);boolean ongoing=false;
                try{
                    var payload=new JSONObject(new String(crypto.decrypt(c.getString(6),c.getBlob(7)),StandardCharsets.UTF_8));
                    title=payload.optString("title","");text=payload.optString("text","");
                    channel=payload.optString("channel","");keyDigest=payload.optString("keyDigest","");
                    ongoing=payload.optBoolean("ongoing",false);posted=payload.optLong("posted",c.getLong(2));
                }catch(java.security.GeneralSecurityException bad){title="[Encrypted content unavailable]";}
                boolean redacted=c.getInt(5)!=0;
                String event=c.getString(3),category=c.getString(4);
                out.add(new Row(c.getLong(0),c.getString(1),c.getLong(2),event,category,redacted,title,text,
                    NotificationKind.classify(category,ongoing,redacted,event),channel,ongoing,posted,keyDigest));
            }
        }
        return out;
    }
    /** Per-package counts for the history summary card: package, count, last observed time. */
    synchronized List<String[]> appSummary(int limit){
        List<String[]> out=new ArrayList<>();
        try(var c=getReadableDatabase().rawQuery("SELECT pkg, COUNT(*) AS n, MAX(observed) AS last FROM events GROUP BY pkg ORDER BY last DESC LIMIT ?",new String[]{Integer.toString(Math.max(1,Math.min(limit,200)))})){
            while(c.moveToNext()) out.add(new String[]{c.getString(0),Long.toString(c.getLong(1)),Long.toString(c.getLong(2))});
        }
        return out;
    }
    synchronized String repair(){
        StringBuilder out=new StringBuilder();
        try(var c=getReadableDatabase().rawQuery("PRAGMA integrity_check",null)){
            if(c.moveToFirst())out.append("integrity=").append(c.getString(0));
        }
        try{getWritableDatabase().execSQL("VACUUM");out.append(" · vacuum=ok");}catch(Exception e){out.append(" · vacuum=failed");}
        out.append(" · size=").append(sizeBytes());
        return out.toString();
    }
    synchronized long sizeBytes(){
        try{return app.getDatabasePath("hosted_ynotify.db").length();}catch(Exception e){return 0L;}
    }
    synchronized void clear(){getWritableDatabase().delete("events",null,null);}
    synchronized void deleteRow(long id){getWritableDatabase().delete("events","id = ?",new String[]{Long.toString(id)});}
    synchronized long count(){
        try(var c=getReadableDatabase().rawQuery("SELECT COUNT(*) FROM events",null)){
            return c.moveToFirst()?c.getLong(0):0L;
        }
    }
    synchronized long[] range(){
        try(var c=getReadableDatabase().rawQuery("SELECT MIN(observed), MAX(observed) FROM events",null)){
            if(c.moveToFirst()&&!c.isNull(0))return new long[]{c.getLong(0),c.getLong(1)};
        }
        return new long[]{0L,0L};
    }
    synchronized Map<String,Integer> kindCounts(){
        Map<String,Integer> counts=new LinkedHashMap<>();
        try(var c=getReadableDatabase().rawQuery("SELECT category, event, redacted FROM events",null)){
            while(c.moveToNext()){
                String kind=NotificationKind.classify(c.getString(0),false,c.getInt(2)!=0,c.getString(1));
                counts.merge(kind,1,Integer::sum);
            }
        }
        return counts;
    }
}
