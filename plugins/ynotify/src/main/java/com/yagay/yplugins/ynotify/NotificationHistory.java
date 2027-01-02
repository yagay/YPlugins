package com.yagay.yplugins.ynotify;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import com.yagay.common.services.YAndroidSecretBox;
import com.yagay.common.services.hosted.YHostedNotificationFeed;
import org.json.JSONArray;
import org.json.JSONObject;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Local history with per-event authenticated encryption using Common's Android Keystore.
 * Package, timestamps and event kind are index metadata; notification content is never plaintext on disk. */
final class NotificationHistory extends SQLiteOpenHelper {
    record Row(long id,String pkg,long time,String event,String category,boolean redacted,String title,String text,String kind,
               String channel,boolean ongoing,long postedAt,String keyDigest,
               boolean bubble,boolean fullscreen,boolean silent,boolean foregroundService,boolean groupSummary,
               boolean clearable,String subText,String summaryText,String actions,int progress,int progressMax,
               boolean progressIndeterminate,int flags,int visibility,int number,String groupDigest,
               String detail,String subtype,String presentation,String status,String classificationSource,
               boolean classificationLocked,String revisions){}
    private static final class Lifecycle{final List<Object[]> posted=new ArrayList<>();final List<Object[]> removed=new ArrayList<>();boolean isRemoved;}
    private static final int VERSION=2;
    private static final int MAX_BACKUP_ROWS=50000;
    private static final int MAX_BACKUP_CHARS=24*1024*1024;
    private final YAndroidSecretBox crypto=new YAndroidSecretBox("hosted.ynotify");
    private final Context app;
    NotificationHistory(Context app){super(app,"hosted_ynotify.db",null,VERSION);this.app=app;}
    @Override public void onCreate(SQLiteDatabase db){
        db.execSQL("CREATE TABLE events(id INTEGER PRIMARY KEY AUTOINCREMENT,pkg TEXT NOT NULL,notification_key TEXT NOT NULL,posted INTEGER NOT NULL,observed INTEGER NOT NULL,event TEXT NOT NULL,category TEXT NOT NULL,redacted INTEGER NOT NULL,scope TEXT NOT NULL,content BLOB NOT NULL)");
        db.execSQL("CREATE INDEX events_time ON events(observed DESC)");
        db.execSQL("CREATE INDEX events_package ON events(pkg,observed DESC)");
        db.execSQL("CREATE INDEX events_lifecycle ON events(pkg,notification_key,posted,event)");
    }
    @Override public void onUpgrade(SQLiteDatabase db,int oldVersion,int newVersion){
        if(oldVersion<2){
            db.execSQL("CREATE INDEX IF NOT EXISTS events_lifecycle ON events(pkg,notification_key,posted,event)");
        }
    }

    private JSONObject payload(YHostedNotificationFeed.Entry e,String kind)throws Exception{
        JSONObject detail=NotificationDetail.extract(app,e);
        String subtype=NotificationKind.subtype(kind,e.category(),e.event(),e.title(),e.text(),e.channel(),e.actions());
        return new JSONObject()
            .put("title",e.title()).put("text",e.text()).put("subText",e.subText())
            .put("summaryText",e.summaryText()).put("actions",e.actions())
            .put("channel",e.channel()).put("ongoing",e.ongoing()).put("posted",e.postedAt())
            .put("observed",e.observedAt()).put("keyDigest",e.keyDigest()).put("category",e.category())
            .put("event",e.event()).put("redacted",e.redacted()).put("clearable",e.clearable())
            .put("groupSummary",e.groupSummary()).put("bubble",e.bubble()).put("fullscreen",e.fullscreen())
            .put("silent",e.silent()).put("foregroundService",e.foregroundService())
            .put("conversation",e.conversation()).put("progress",e.progress())
            .put("progressMax",e.progressMax()).put("progressIndeterminate",e.progressIndeterminate())
            .put("flags",e.flags()).put("visibility",e.visibility()).put("number",e.number())
            .put("groupDigest",e.groupDigest()).put("kind",kind)
            .put("subtype",subtype).put("detail",detail)
            .put("classificationSource","heuristic-v2").put("classificationVersion",2)
            .put("classificationLocked",false).put("manualSubtype","").put("revisions",new JSONArray());
    }

    private String kindOf(String category,boolean ongoing,boolean redacted,String event,JSONObject payload){
        return NotificationKind.classify(category,ongoing,redacted,event,
            payload.optBoolean("bubble",false),payload.optBoolean("fullscreen",false),
            payload.optBoolean("silent",false),payload.optBoolean("foregroundService",false),
            payload.optBoolean("conversation",false),payload.optInt("progressMax",0),
            payload.optBoolean("progressIndeterminate",false),payload.optBoolean("mediaSession",false));
    }

    private Row rowFromCursor(Cursor c)throws Exception{
        String title="",text="",subText="",summaryText="",actions="",channel="",keyDigest="",groupDigest="";
        long posted=c.getLong(2);
        JSONObject payload=new JSONObject();
        try{
            payload=new JSONObject(new String(crypto.decrypt(c.getString(6),c.getBlob(7)),StandardCharsets.UTF_8));
            title=payload.optString("title","");text=payload.optString("text","");
            subText=payload.optString("subText","");summaryText=payload.optString("summaryText","");
            actions=payload.optString("actions","");channel=payload.optString("channel","");
            keyDigest=payload.optString("keyDigest","");groupDigest=payload.optString("groupDigest","");
            posted=payload.optLong("posted",c.getLong(2));
        }catch(java.security.GeneralSecurityException bad){title="[Encrypted content unavailable]";}
        catch(Exception bad){title="[Content unavailable]";}
        boolean redacted=c.getInt(5)!=0;
        String event=c.getString(3),category=c.getString(4);
        boolean ongoing=payload.optBoolean("ongoing",false);
        String kind=kindOf(category,ongoing,redacted,event,payload);
        String manual=payload.optString("manualSubtype","");
        String subtype=!manual.isEmpty()?manual:NotificationKind.subtype(kind,category,event,title,text,channel,actions);
        String presentation=payload.optBoolean("fullscreen",false)?"fullscreen":
            payload.optBoolean("bubble",false)?"bubble":
            (payload.optInt("progressMax",0)>0||payload.optBoolean("progressIndeterminate",false))?"progress":
            payload.optBoolean("foregroundService",false)?"foreground_service":
            payload.optBoolean("silent",false)?"silent":"alert";
        JSONArray revisions=payload.optJSONArray("revisions");
        String status="removed".equals(event)?"removed":("ui".equals(category)?"ui":(revisions!=null&&revisions.length()>0?"updated":"active"));
        JSONObject detail=payload.optJSONObject("detail");
        String detailText=detail==null?"{}":detail.toString();
        String source=payload.optString("classificationSource","heuristic-v2");
        boolean locked=payload.optBoolean("classificationLocked",false);
        return new Row(c.getLong(0),c.getString(1),c.getLong(2),event,category,redacted,title,text,kind,
            channel,ongoing,posted,keyDigest,payload.optBoolean("bubble",false),payload.optBoolean("fullscreen",false),
            payload.optBoolean("silent",false),payload.optBoolean("foregroundService",false),
            payload.optBoolean("groupSummary",false),payload.optBoolean("clearable",false),
            subText,summaryText,actions,payload.optInt("progress",0),payload.optInt("progressMax",0),
            payload.optBoolean("progressIndeterminate",false),payload.optInt("flags",0),
            payload.optInt("visibility",0),payload.optInt("number",0),groupDigest,
            detailText,subtype,presentation,status,source,locked,revisions==null?"[]":revisions.toString());
    }

    synchronized void add(YHostedNotificationFeed.Entry e,int retention)throws Exception{
        var db=getWritableDatabase();
        db.setMaximumSize(128L*1024*1024);
        String event=e.event()==null?"posted":e.event();
        long existingId=-1L,existingPosted=e.postedAt(),existingObserved=e.observedAt();
        if("posted".equals(event)){
            try(var c=db.rawQuery("SELECT id,posted,observed FROM events WHERE pkg=? AND notification_key=? AND event='posted' AND observed<=? ORDER BY observed DESC,id DESC LIMIT 1",
                    new String[]{e.packageName(),e.keyDigest(),Long.toString(e.observedAt())})){
                if(c.moveToFirst()){
                    long id=c.getLong(0),posted=c.getLong(1),observed=c.getLong(2);
                    boolean removed=false;
                    try(var r=db.rawQuery("SELECT COUNT(*) FROM events WHERE pkg=? AND notification_key=? AND event='removed' AND observed>? AND observed<=?",
                            new String[]{e.packageName(),e.keyDigest(),Long.toString(observed),Long.toString(e.observedAt())})){
                        removed=r.moveToFirst()&&r.getLong(0)>0;
                    }
                    if(!removed){existingId=id;existingPosted=posted;existingObserved=observed;}
                }
            }
        }else{
            try(var c=db.query("events",new String[]{"id"},"pkg=? AND notification_key=? AND posted=? AND event=?",
                    new String[]{e.packageName(),e.keyDigest(),Long.toString(e.postedAt()),event},null,null,"id DESC","1")){
                if(c.moveToFirst())existingId=c.getLong(0);
            }
        }
        String scope=UUID.randomUUID().toString();
        JSONObject payload=payload(e,kindOf(e.category(),e.ongoing(),e.redacted(),event,payload(e,"")));
        if(existingId>0&&"posted".equals(event)){
            payload.put("posted",existingPosted);
            try(var old=db.rawQuery("SELECT scope,content FROM events WHERE id=?",new String[]{Long.toString(existingId)})){
                if(old.moveToFirst()){
                    JSONObject previous=new JSONObject(new String(crypto.decrypt(old.getString(0),old.getBlob(1)),StandardCharsets.UTF_8));
                    JSONArray revisions=previous.optJSONArray("revisions");
                    if(revisions==null)revisions=new JSONArray();
                    if(previous.optString("title","").length()>0||previous.optString("text","").length()>0){
                        JSONObject rev=new JSONObject();
                        rev.put("observed",previous.optLong("observed",existingObserved));
                        rev.put("title",previous.optString("title",""));
                        rev.put("text",previous.optString("text",""));
                        rev.put("subText",previous.optString("subText",""));
                        rev.put("actions",previous.optString("actions",""));
                        rev.put("flags",previous.optInt("flags",0));
                        revisions.put(rev);
                        while(revisions.length()>20)revisions.remove(0);
                    }
                    payload.put("revisions",revisions);
                    if(previous.optBoolean("classificationLocked",false)){
                        payload.put("classificationLocked",true);
                        payload.put("manualSubtype",previous.optString("manualSubtype",""));
                        payload.put("classificationSource",previous.optString("classificationSource","manual"));
                    }
                }
            }catch(Exception ignored){}
        }
        byte[] secret=crypto.encrypt(scope,payload.toString().getBytes(StandardCharsets.UTF_8));
        ContentValues v=new ContentValues();
        v.put("pkg",e.packageName());v.put("notification_key",e.keyDigest());v.put("posted",e.postedAt());v.put("observed",e.observedAt());
        v.put("event",event);v.put("category",e.category());v.put("redacted",e.redacted()?1:0);v.put("scope",scope);v.put("content",secret);
        if(existingId>0){
            v.remove("pkg");v.remove("notification_key");v.remove("posted");v.remove("event");
            if("posted".equals(event))v.put("observed",Math.max(existingObserved,e.observedAt()));
            db.update("events",v,"id = ?",new String[]{Long.toString(existingId)});
        }else{
            db.insertOrThrow("events",null,v);
        }
        prune(retention);
    }

    /** Record a transient UI surface token from the host accessibility service with bounded local detail. */
    synchronized void addUi(String pkg,String kind,long observedAt,int retention)throws Exception{
        addUi(pkg,kind,observedAt,retention,"{}");
    }
    synchronized void addUi(String pkg,String kind,long observedAt,int retention,String detailJson)throws Exception{
        if(pkg==null||pkg.isEmpty()||kind==null||kind.isEmpty())return;
        var db=getWritableDatabase();
        db.setMaximumSize(128L*1024*1024);
        try(var c=db.query("events",new String[]{"id"},"pkg=? AND event=? AND observed>=?",
                new String[]{pkg,kind,Long.toString(observedAt-1500L)},null,null,"observed DESC","1")){
            if(c.moveToFirst())return;
        }
        String scope=UUID.randomUUID().toString();
        JSONObject payload=new JSONObject()
            .put("title",kind).put("text","").put("subText","").put("summaryText","").put("actions","")
            .put("channel","").put("ongoing",false).put("posted",observedAt).put("observed",observedAt)
            .put("keyDigest","ui:"+kind).put("category","ui").put("event",kind).put("redacted",false)
            .put("clearable",true).put("groupSummary",false).put("bubble",false).put("fullscreen",false)
            .put("silent",true).put("foregroundService",false).put("conversation",false)
            .put("progress",0).put("progressMax",0).put("progressIndeterminate",false)
            .put("flags",0).put("visibility",0).put("number",0).put("groupDigest","").put("kind",kind)
            .put("subtype",kind).put("detail",new JSONObject(detailJson))
            .put("classificationSource","ui-event-v2").put("classificationVersion",2)
            .put("classificationLocked",false).put("manualSubtype","").put("revisions",new JSONArray());
        byte[] secret=crypto.encrypt(scope,payload.toString().getBytes(StandardCharsets.UTF_8));
        ContentValues v=new ContentValues();
        v.put("pkg",pkg);v.put("notification_key","ui:"+kind);v.put("posted",observedAt);v.put("observed",observedAt);
        v.put("event",kind);v.put("category","ui");v.put("redacted",0);v.put("scope",scope);v.put("content",secret);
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
        return latest(filter,packageFilter,page,sinceMs,eventFilter,kindFilter,"all","all");
    }
    synchronized List<Row> latest(String filter,String packageFilter,int page,long sinceMs,String eventFilter,String kindFilter,String statusFilter,String presentationFilter)throws Exception{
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
        }else if(eventFilter!=null&&!eventFilter.isEmpty()&&!"all".equals(eventFilter)){
            if(where.length()>0)where.append(" AND ");where.append("event = ?");argList.add(eventFilter);
        }
        String selection=where.length()==0?null:where.toString();
        String[] args=argList.isEmpty()?null:argList.toArray(new String[0]);
        var db=getReadableDatabase();
        int skip=Math.max(0,page*300);
        String limitClause=globalScan?"5000":(skip+",300");
        try(var c=db.query("events",new String[]{"id","pkg","observed","event","category","redacted","scope","content"},selection,args,null,null,"observed DESC,id DESC",limitClause)){
            int matched=0;
            while(c.moveToNext()){
                Row row=rowFromCursor(c);
                if(!NotificationKind.matches(kindFilter,row.kind())&&!kindFilter.equals(row.subtype()))continue;
                if(statusFilter!=null&&!statusFilter.isEmpty()&&!"all".equals(statusFilter)&&!statusFilter.equals(row.status()))continue;
                if(presentationFilter!=null&&!presentationFilter.isEmpty()&&!"all".equals(presentationFilter)&&!presentationFilter.equals(row.presentation()))continue;
                if(!query.isEmpty()&&!(row.pkg()+" "+row.title()+" "+row.text()+" "+row.subText()+" "+row.summaryText()+" "+row.actions()+" "+row.category()+" "+row.kind()+" "+row.subtype()+" "+row.channel()+" "+row.detail()).toLowerCase(Locale.ROOT).contains(query))continue;
                if(globalScan){if(matched++<skip)continue;}
                out.add(row);
                if(out.size()>=300)break;
            }
        }
        return out;
    }
    /** Portable plaintext history for the plugin backup; restored rows are re-encrypted locally. */
    synchronized JSONArray exportBackup()throws Exception{
        JSONArray out=new JSONArray();
        try(var c=getReadableDatabase().query("events",
                new String[]{"pkg","notification_key","posted","observed","event","category","redacted","scope","content"},
                null,null,null,null,"id ASC")){
            while(c.moveToNext()){
                if(out.length()>=MAX_BACKUP_ROWS)throw new IllegalStateException("notification history too large");
                String payload=new String(crypto.decrypt(c.getString(7),c.getBlob(8)),StandardCharsets.UTF_8);
                JSONObject item=new JSONObject();
                item.put("pkg",c.getString(0));item.put("key",c.getString(1));
                item.put("posted",c.getLong(2));item.put("observed",c.getLong(3));
                item.put("event",c.getString(4));item.put("category",c.getString(5));
                item.put("redacted",c.getInt(6)!=0);item.put("payload",new JSONObject(payload));
                out.put(item);
                if(out.length()%100==0&&out.toString().length()>MAX_BACKUP_CHARS)
                    throw new IllegalStateException("notification history too large");
            }
        }
        if(out.toString().length()>MAX_BACKUP_CHARS)throw new IllegalStateException("notification history too large");
        return out;
    }

    synchronized void validateBackup(JSONArray rows)throws Exception{parseBackup(rows);}

    private List<Object[]> parseBackup(JSONArray rows)throws Exception{
        if(rows==null)throw new IllegalArgumentException("missing notification history");
        if(rows.length()>MAX_BACKUP_ROWS)throw new IllegalArgumentException("notification history too large");
        List<Object[]> parsed=new ArrayList<>();
        for(int i=0;i<rows.length();i++){
            JSONObject item=rows.optJSONObject(i);
            if(item==null)throw new IllegalArgumentException("invalid notification history row");
            String pkg=item.optString("pkg","");
            if(pkg.isEmpty()||pkg.length()>200||!pkg.matches("[A-Za-z0-9_][A-Za-z0-9_.-]*"))
                throw new IllegalArgumentException("invalid notification package");
            String key=item.optString("key","");
            if(key.isEmpty()||key.length()>256)throw new IllegalArgumentException("invalid notification key");
            long posted=item.optLong("posted",-1L),observed=item.optLong("observed",-1L);
            if(posted<0L||observed<0L)throw new IllegalArgumentException("invalid notification time");
            String event=item.optString("event",""),category=item.optString("category","");
            if(event.isEmpty()||event.length()>64||category.length()>64)
                throw new IllegalArgumentException("invalid notification event");
            JSONObject payload=item.optJSONObject("payload");
            if(payload==null)throw new IllegalArgumentException("invalid notification payload");
            parsed.add(new Object[]{pkg,key,posted,observed,event,category,item.optBoolean("redacted",false),payload});
        }
        return parsed;
    }

    /** Replace history with a validated backup and re-encrypt rows with this device's keystore key. */
    synchronized int restoreBackup(JSONArray rows)throws Exception{
        List<Object[]> parsed=parseBackup(rows);
        SQLiteDatabase db=getWritableDatabase();
        db.setMaximumSize(128L*1024*1024);
        db.beginTransaction();
        try{
            db.delete("events",null,null);
            for(Object[] row:parsed){
                String scope=UUID.randomUUID().toString();
                byte[] secret=crypto.encrypt(scope,((JSONObject)row[7]).toString().getBytes(StandardCharsets.UTF_8));
                ContentValues v=new ContentValues();
                v.put("pkg",(String)row[0]);v.put("notification_key",(String)row[1]);
                v.put("posted",(Long)row[2]);v.put("observed",(Long)row[3]);
                v.put("event",(String)row[4]);v.put("category",(String)row[5]);
                v.put("redacted",((Boolean)row[6])?1:0);v.put("scope",scope);v.put("content",secret);
                db.insertOrThrow("events",null,v);
            }
            db.setTransactionSuccessful();
        }finally{db.endTransaction();}
        return parsed.size();
    }

    /** Bounded export of decrypted rows for a user-requested JSON backup. */
    synchronized List<Row> exportRows(int limit)throws Exception{
        List<Row> out=new ArrayList<>();
        try(var c=getReadableDatabase().query("events",new String[]{"id","pkg","observed","event","category","redacted","scope","content"},null,null,null,null,"observed DESC,id DESC",Integer.toString(Math.max(1,Math.min(limit,5000))))){
            while(c.moveToNext()){
                try{out.add(rowFromCursor(c));}catch(Exception ignored){}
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

    /** Merge duplicate posted/removed/UI rows and reclassify every row with the current classifier. */
    synchronized String repairDetails(){
        int scanned=0,merged=0,uiMerged=0,reclassified=0,failed=0;
        SQLiteDatabase db=getWritableDatabase();
        try{
            db.beginTransaction();
            List<Object[]> rows=new ArrayList<>();
            try(var c=db.rawQuery("SELECT id,pkg,notification_key,posted,observed,event,category,redacted,scope,content FROM events ORDER BY observed ASC,id ASC",null)){
                while(c.moveToNext()) rows.add(new Object[]{c.getLong(0),c.getString(1),c.getString(2),c.getLong(3),c.getLong(4),c.getString(5),c.getString(6),c.getInt(7)!=0,c.getString(8),c.getBlob(9)});
            }
            scanned=rows.size();
            Set<Long> deleted=new HashSet<>();
            List<Lifecycle> lifecycles=new ArrayList<>();
            Map<String,Lifecycle> active=new LinkedHashMap<>();
            for(Object[] row:rows){
                String event=(String)row[5];
                if(!"posted".equals(event)&&!"removed".equals(event))continue;
                String key=row[1]+"|"+row[2];
                Lifecycle lc=active.get(key);
                if("posted".equals(event)){
                    if(lc==null||lc.isRemoved){lc=new Lifecycle();active.put(key,lc);lifecycles.add(lc);}
                    lc.posted.add(row);
                }else{
                    if(lc==null){lc=new Lifecycle();active.put(key,lc);lifecycles.add(lc);}
                    lc.isRemoved=true;lc.removed.add(row);
                }
            }
            for(Lifecycle lc:lifecycles){
                merged+=mergeRowGroup(db,lc.posted,deleted);
                merged+=mergeRowGroup(db,lc.removed,deleted);
            }
            Map<String,Long> lastUi=new HashMap<>();
            for(Object[] row:rows){
                long id=(Long)row[0];if(deleted.contains(id))continue;
                String event=(String)row[5];
                if("posted".equals(event)||"removed".equals(event))continue;
                String key=row[1]+"|"+event;
                long observed=(Long)row[4];
                Long previous=lastUi.get(key);
                if(previous!=null&&Math.abs(observed-previous)<1500L){db.delete("events","id = ?",new String[]{Long.toString(id)});deleted.add(id);uiMerged++;continue;}
                lastUi.put(key,observed);
            }
            rows.removeIf(r->deleted.contains((Long)r[0]));
            for(Object[] row:rows){
                long id=(Long)row[0];String scope=(String)row[8];
                try{
                    JSONObject payload=new JSONObject(new String(crypto.decrypt(scope,(byte[])row[9]),StandardCharsets.UTF_8));
                    if(payload.optBoolean("classificationLocked",false))continue;
                    String kind=kindOf((String)row[6],payload.optBoolean("ongoing",false),(Boolean)row[7],(String)row[5],payload);
                    String subtype=NotificationKind.subtype(kind,(String)row[6],(String)row[5],payload.optString("title",""),payload.optString("text",""),payload.optString("channel",""),payload.optString("actions",""));
                    if(!kind.equals(payload.optString("kind",""))||!subtype.equals(payload.optString("subtype",""))){
                        payload.put("kind",kind);payload.put("subtype",subtype);
                        payload.put("classificationSource","heuristic-v2");payload.put("classificationVersion",2);
                        ContentValues v=new ContentValues();
                        v.put("content",crypto.encrypt(scope,payload.toString().getBytes(StandardCharsets.UTF_8)));
                        db.update("events",v,"id = ?",new String[]{Long.toString(id)});
                        reclassified++;
                    }
                }catch(Exception bad){failed++;}
            }
            db.setTransactionSuccessful();
            db.endTransaction();
        }catch(Exception error){
            try{db.endTransaction();}catch(Exception ignored){}
            return "repair failed: "+error.getClass().getSimpleName();
        }
        return "scanned="+scanned+" · merged="+merged+" · ui_merged="+uiMerged+" · reclassified="+reclassified+(failed>0?" · decrypt_failed="+failed:"");
    }

    private static int mergeRowGroup(SQLiteDatabase db,List<Object[]> group,Set<Long> deleted){
        if(group.size()<2)return 0;
        group.sort(Comparator.comparingLong((Object[] r)->(Long)r[4]).thenComparingLong(r->(Long)r[0]));
        Object[] canonical=group.get(0),latest=group.get(group.size()-1);
        ContentValues v=new ContentValues();
        v.put("observed",(Long)latest[4]);v.put("category",(String)latest[6]);v.put("redacted",((Boolean)latest[7])?1:0);
        v.put("scope",(String)latest[8]);v.put("content",(byte[])latest[9]);
        db.update("events",v,"id = ?",new String[]{Long.toString((Long)canonical[0])});
        canonical[4]=latest[4];canonical[6]=latest[6];canonical[7]=latest[7];canonical[8]=latest[8];canonical[9]=latest[9];
        int merged=0;
        for(int i=1;i<group.size();i++){long id=(Long)group.get(i)[0];db.delete("events","id = ?",new String[]{Long.toString(id)});deleted.add(id);merged++;}
        return merged;
    }

    synchronized String repair(){
        StringBuilder out=new StringBuilder();
        out.append(repairDetails());
        try(var c=getReadableDatabase().rawQuery("PRAGMA integrity_check",null)){
            if(c.moveToFirst())out.append(" · integrity=").append(c.getString(0));
        }
        try{getWritableDatabase().execSQL("VACUUM");out.append(" · vacuum=ok");}catch(Exception e){out.append(" · vacuum=failed");}
        out.append(" · size=").append(sizeBytes());
        return out.toString();
    }
    synchronized long sizeBytes(){
        try{return app.getDatabasePath("hosted_ynotify.db").length();}catch(Exception e){return 0L;}
    }
    synchronized void clear(){getWritableDatabase().delete("events",null,null);}
    synchronized int clearPackage(String pkg){
        if(pkg==null||pkg.isEmpty())return 0;
        return getWritableDatabase().delete("events","pkg = ?",new String[]{pkg});
    }
    synchronized boolean setManualSubtype(long id,String subtype){
        if(subtype==null||subtype.isEmpty())return false;
        SQLiteDatabase db=getWritableDatabase();
        try(var c=db.query("events",new String[]{"scope","content"},"id = ?",new String[]{Long.toString(id)},null,null,null)){
            if(!c.moveToFirst())return false;
            String scope=c.getString(0);
            JSONObject payload=new JSONObject(new String(crypto.decrypt(scope,c.getBlob(1)),StandardCharsets.UTF_8));
            payload.put("manualSubtype",subtype);
            payload.put("classificationLocked",true);
            payload.put("classificationSource","manual");
            ContentValues v=new ContentValues();
            v.put("content",crypto.encrypt(scope,payload.toString().getBytes(StandardCharsets.UTF_8)));
            return db.update("events",v,"id = ?",new String[]{Long.toString(id)})>0;
        }catch(Exception bad){return false;}
    }
    synchronized List<Row> byPackage(String pkg,int limit)throws Exception{
        List<Row> out=new ArrayList<>();
        try(var c=getReadableDatabase().query("events",new String[]{"id","pkg","observed","event","category","redacted","scope","content"},"pkg = ?",new String[]{pkg},null,null,"observed DESC,id DESC",Integer.toString(Math.max(1,Math.min(limit,500))))){
            while(c.moveToNext()){try{out.add(rowFromCursor(c));}catch(Exception ignored){}}
        }
        return out;
    }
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
        try(var c=getReadableDatabase().query("events",new String[]{"id","pkg","observed","event","category","redacted","scope","content"},null,null,null,null,"observed DESC,id DESC",null)){
            while(c.moveToNext()){
                try{Row row=rowFromCursor(c);counts.merge(row.kind(),1,Integer::sum);}catch(Exception ignored){}
            }
        }
        return counts;
    }
}
