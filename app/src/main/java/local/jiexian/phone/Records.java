package local.jiexian.phone;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import java.io.File;
import java.util.ArrayList;
import java.util.List;

final class Records extends SQLiteOpenHelper {
    record Entry(String id, long started, long ended, String number, String category, String note, String transcript, String status, boolean callback) {}
    private static Records instance;
    static synchronized Records get(Context c) {
        if (instance == null) instance = new Records(c.getApplicationContext());
        return instance;
    }
    private Records(Context c) { super(c, "calls.db", null, 2); }
    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE calls(id TEXT PRIMARY KEY, started INTEGER NOT NULL, ended INTEGER NOT NULL DEFAULT 0, number TEXT NOT NULL, category TEXT NOT NULL DEFAULT '', note TEXT NOT NULL DEFAULT '', transcript TEXT NOT NULL DEFAULT '', status TEXT NOT NULL, callback INTEGER NOT NULL DEFAULT 0)");
    }
    static final String ADD_CALLBACK="ALTER TABLE calls ADD COLUMN callback INTEGER NOT NULL DEFAULT 0";
    static final String MIGRATE_NOTES="""
            UPDATE calls SET callback=CASE substr(note,-1) WHEN '是' THEN 1 ELSE 0 END,
                note=substr(note,1,length(note)-length(char(10)||'需要机主回电：是'))
            WHERE instr(note,char(0))=0 AND substr(note,-length(char(10)||'需要机主回电：是'))
                IN (char(10)||'需要机主回电：是',char(10)||'需要机主回电：否')
            """;
    @Override public void onUpgrade(SQLiteDatabase db,int from,int to){
        if(from!=1 || to!=2)throw new IllegalStateException("Unexpected database version");
        db.execSQL(ADD_CALLBACK);
        db.execSQL(MIGRATE_NOTES);
    }
    private volatile String activeId="";
    static final String RECOVER_ORPHANS="UPDATE calls SET ended=CASE WHEN started>0 THEN started ELSE ? END,"+
            "status='代接中断' WHERE ended=0 AND id<>?";
    @Override public void onOpen(SQLiteDatabase db){
        super.onOpen(db);
        if(!db.isReadOnly())db.execSQL(RECOVER_ORPHANS,new Object[]{System.currentTimeMillis(),activeId});
    }
    static String cleanNote(String note){
        return note.replaceFirst("(?:\\s*需要机主回电[：:]\\s*[是否]\\s*)+$","").stripTrailing();
    }
    static File audio(Context c, String id) { return new File(c.getFilesDir(), id + ".wav"); }
    void start(String id, String number, boolean test) {
        ContentValues v = new ContentValues();
        v.put("id",id); v.put("started",System.currentTimeMillis()); v.put("number",number); v.put("status",test ? "线路测试" : "通话中");
        activeId=id;
        getWritableDatabase().insertOrThrow("calls",null,v);
    }
    void update(String id, String category, String note, String transcript, String status, boolean callback, boolean finished) {
        ContentValues v = new ContentValues(); v.put("category",category); v.put("note",note); v.put("transcript",transcript); v.put("status",status);
        v.put("callback",callback?1:0);
        if (finished) v.put("ended",System.currentTimeMillis());
        getWritableDatabase().update("calls",v,"id=?",new String[]{id});
        if(finished){activeId="";changed();}
    }
    volatile long summaryRevision;
    synchronized void changed(){summaryRevision++;}
    static String summaryCategory(String original,String proposed){
        return "催收".equals(original) || "骚扰".equals(original)?original:proposed;
    }
    boolean summarized(String id,String original,DeepSeekSummary.Summary result){
        ContentValues v=new ContentValues();
        v.put("category",summaryCategory(original,result.category()));
        v.put("note",cleanNote(result.note()));
        v.put("callback",result.callback()?1:0);
        if(getWritableDatabase().update("calls",v,"id=? AND ended>0 AND category=?",new String[]{id,original})==0)return false;
        changed();return true;
    }
    private Entry read(Cursor c) { return new Entry(c.getString(0),c.getLong(1),c.getLong(2),c.getString(3),c.getString(4),c.getString(5),c.getString(6),c.getString(7),c.getInt(8)!=0); }
    private static final String FIELDS = "id,started,ended,number,category,note,transcript,status,callback";
    record Recent(String id,long started,String category,String note,String status,String number,boolean callback){
        String displayNumber(){return number.isBlank()?"未知号码":number;}
        String label(){return (callback?"需回电·":"")+(category.isBlank()?"来电代接":category);}
        String summary(){return note.isBlank()?status:note;}
    }
    private static final String RECENT="SELECT id,started,category,note,status,number,callback FROM calls";
    private Recent recentRow(Cursor c){return new Recent(c.getString(0),c.getLong(1),c.getString(2),c.getString(3),c.getString(4),c.getString(5),c.getInt(6)!=0);}
    Recent result(String id){
        try(Cursor c=getReadableDatabase().rawQuery(RECENT+" WHERE id=? AND ended>0",new String[]{id})){
            return c.moveToFirst()?recentRow(c):null;
        }
    }
    List<Recent> recent() {
        ArrayList<Recent> list=new ArrayList<>();
        try(Cursor c=getReadableDatabase().rawQuery(RECENT+" ORDER BY started DESC LIMIT 100",null)){
            while(c.moveToNext())list.add(recentRow(c));
        }
        return list;
    }
    Entry entry(String id) {
        try(Cursor c=getReadableDatabase().rawQuery("SELECT "+FIELDS+" FROM calls WHERE id=?",new String[]{id})){return c.moveToFirst()?read(c):null;}
    }
    void remove(Context c, String id) { getWritableDatabase().delete("calls","id=?",new String[]{id}); audio(c,id).delete(); }
}
