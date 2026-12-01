package local.jiexian.phone;

import java.util.LinkedHashMap;

final class CallNotes {
    private record Edit(String category,String note,Boolean callback){}
    private final LinkedHashMap<String,Edit> edits=new LinkedHashMap<>();
    String category="",note="";
    boolean needsCallback;

    void record(String id,String group,String message,Boolean callback){
        Edit edit=new Edit(group,callback==null?message:Records.cleanNote(message),callback);
        edits.put(id,edit);
        apply(edit);
    }
    boolean cancel(String id){
        if(edits.remove(id)==null)return false;
        category="";note="";needsCallback=false;
        for(Edit edit:edits.values())apply(edit);
        return true;
    }
    private void apply(Edit edit){
        category=edit.category;note=edit.note;
        if(edit.callback!=null)needsCallback=edit.callback;
    }
}
