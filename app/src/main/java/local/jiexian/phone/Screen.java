package local.jiexian.phone;

import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Bundle;
import android.text.InputType;
import android.text.TextUtils;
import android.view.*;
import android.view.inputmethod.InputMethodManager;
import android.widget.*;
import java.util.ArrayList;
import java.util.List;

/**
 * Base screen and design system for 0.5.0. Every colour used by a view created here is explicit,
 * so text, hints, switches and dialogs stay readable whether the phone is in light or night mode.
 */
class Screen extends Activity {
    static final int PAGE=0xFFF3F5F7, CARD=0xFFFFFFFF, LINE=0xFFE5E9EF, FIELD=0xFFF8FAFC, FIELD_LINE=0xFFDCE2EA;
    static final int INK=0xFF0F172A, BODY=0xFF334155, MUTED=0xFF64748B, HINT=0xFF94A3B8;
    static final int TEAL=0xFF0F766E, TEAL_DARK=0xFF115E59, TEAL_SOFT=0xFFCCFBF1, TEAL_WASH=0xFFF0FDFA;
    static final int GREEN=0xFF15803D, GREEN_SOFT=0xFFDCFCE7;
    static final int AMBER=0xFFB45309, AMBER_SOFT=0xFFFEF3C7;
    static final int RED=0xFFB91C1C, RED_SOFT=0xFFFEE2E2;
    static final int SLATE=0xFF475569, SLATE_SOFT=0xFFF1F5F9;
    static final int SKY=0xFF0369A1, SKY_SOFT=0xFFE0F2FE;
    /** Button looks: fill, text and outline colours. {@code GO} is the solid green 「我自己接听」. */
    enum Tone {
        PRIMARY(TEAL,Color.WHITE,0), TONAL(TEAL_WASH,TEAL,TEAL_SOFT), NEUTRAL(SLATE_SOFT,SLATE,0),
        OUTLINE(CARD,BODY,FIELD_LINE), DANGER(CARD,RED,0xFFFECACA), DANGER_SOLID(RED,Color.WHITE,0),
        WARN(AMBER_SOFT,AMBER,0xFFFCD34D), WARN_SOLID(AMBER,Color.WHITE,0), GO(GREEN,Color.WHITE,0), GHOST(0x00000000,TEAL,0);
        final int fill,text,stroke;
        Tone(int fill,int text,int stroke){this.fill=fill;this.text=text;this.stroke=stroke;}
    }

    /**
     * Context-based design kit shared by every {@link Screen} and by {@link CallOverlay}. The overlay
     * runs in a themed application context (never an Activity), so nothing here may assume one.
     */
    static final class Ui {
        final Context c;
        Ui(Context c){this.c=c;}
        int dp(float value){return Math.round(c.getResources().getDisplayMetrics().density*value);}
        LinearLayout column(){LinearLayout v=new LinearLayout(c);v.setOrientation(LinearLayout.VERTICAL);return v;}
        LinearLayout row(){
            LinearLayout r=new LinearLayout(c);r.setOrientation(LinearLayout.HORIZONTAL);r.setGravity(Gravity.CENTER_VERTICAL);
            return r;
        }

        GradientDrawable round(int fill,float radius,int stroke){
            GradientDrawable g=new GradientDrawable();g.setColor(fill);g.setCornerRadius(dp(radius));
            if(stroke!=0)g.setStroke(dp(1),stroke);
            return g;
        }
        Drawable pressable(Drawable content,float radius,int ripple){
            return new RippleDrawable(ColorStateList.valueOf(ripple),content,round(Color.WHITE,radius,0));
        }

        TextView text(String value,float size,int color,boolean bold){
            TextView v=new TextView(c);v.setText(value);v.setTextSize(size);v.setTextColor(color);
            v.setIncludeFontPadding(false);v.setLineSpacing(dp(3),1);v.setHighlightColor(0x660F766E);
            v.setLinkTextColor(TEAL);
            if(bold)v.setTypeface(Typeface.create("sans-serif-medium",Typeface.BOLD));
            return v;
        }

        Button button(String title,Tone tone,Runnable action){
            Button b=new Pill(c);b.setText(title);b.setAllCaps(false);b.setTextSize(15);
            b.setTypeface(Typeface.create("sans-serif-medium",Typeface.BOLD));
            b.setStateListAnimator(null);b.setElevation(0);b.setMinHeight(dp(48));b.setMinimumHeight(dp(48));
            b.setMinWidth(0);b.setMinimumWidth(0);b.setGravity(Gravity.CENTER);
            b.setPadding(dp(16),dp(10),dp(16),dp(10));
            paint(b,tone);
            b.setOnClickListener(v->action.run());
            return b;
        }
        void paint(Button b,Tone tone){
            int ripple=tone==Tone.PRIMARY || tone==Tone.WARN_SOLID || tone==Tone.GO || tone==Tone.DANGER_SOLID?0x40FFFFFF:(tone.text&0x00FFFFFF)|0x26000000;
            b.setBackground(pressable(round(tone.fill,14,tone.stroke),14,ripple));
            b.setTextColor(tone.text);
        }
        Button small(String title,Tone tone,Runnable action){
            Button b=button(title,tone,action);b.setTextSize(13.5f);
            b.setMinHeight(dp(36));b.setMinimumHeight(dp(36));b.setPadding(dp(12),dp(6),dp(12),dp(6));
            return b;
        }

        TextView badge(String value,int fg,int bg){
            TextView v=text(value,12.5f,fg,true);v.setSingleLine(true);v.setGravity(Gravity.CENTER);
            v.setPadding(dp(10),dp(5),dp(10),dp(5));v.setBackground(round(bg,999,0));
            return v;
        }
        void restyle(TextView v,String value,int fg,int bg){v.setText(value);v.setTextColor(fg);v.setBackground(round(bg,999,0));}
        TextView chip(String value,Runnable action){
            TextView v=text(value,14,BODY,false);v.setSingleLine(true);v.setGravity(Gravity.CENTER);
            v.setPadding(dp(14),dp(9),dp(14),dp(9));v.setMinHeight(dp(38));
            chip(v,false);v.setOnClickListener(x->action.run());
            return v;
        }
        void chip(TextView v,boolean selected){
            v.setSelected(selected);
            v.setTextColor(selected?Color.WHITE:BODY);
            v.setTypeface(selected?Typeface.create("sans-serif-medium",Typeface.BOLD):Typeface.DEFAULT);
            v.setBackground(pressable(round(selected?TEAL:CARD,999,selected?0:FIELD_LINE),999,selected?0x40FFFFFF:0x260F766E));
        }

        EditText input(String hint,String value,int type){
            EditText e=new EditText(c);e.setInputType(type);
            boolean multi=(type&InputType.TYPE_TEXT_FLAG_MULTI_LINE)!=0;
            e.setSingleLine(!multi);e.setTextSize(16);e.setText(value);e.setHint(hint);
            e.setTextColor(INK);e.setHintTextColor(HINT);e.setHighlightColor(0x660F766E);
            e.setIncludeFontPadding(false);e.setLineSpacing(dp(4),1);
            e.setPadding(dp(14),dp(13),dp(14),dp(13));e.setMinHeight(dp(50));
            if(multi)e.setGravity(Gravity.TOP|Gravity.START);
            StateListDrawable bg=new StateListDrawable();
            GradientDrawable focused=round(CARD,14,0);focused.setStroke(dp(2),TEAL);
            bg.addState(new int[]{android.R.attr.state_focused},focused);
            bg.addState(new int[]{},round(FIELD,14,FIELD_LINE));
            e.setBackground(bg);
            GradientDrawable cursor=new GradientDrawable();cursor.setColor(TEAL);cursor.setSize(dp(2),dp(20));
            e.setTextCursorDrawable(cursor);
            e.setSaveEnabled(false);
            return e;
        }

        /**
         * Renders turns into {@code box} incrementally: bubbles whose speaker and text are unchanged are
         * kept, so an in-progress text selection or the scroll position is not disturbed by updates.
         */
        void showTurns(LinearLayout box,List<Turn> turns,int maxWidth,float size,boolean selectable){
            int keep=0;
            while(keep<turns.size() && keep<box.getChildCount()){
                View child=box.getChildAt(keep);
                if(!(child.getTag() instanceof String role) || !role.equals(turns.get(keep).role()))break;
                keep++;
            }
            while(box.getChildCount()>keep)box.removeViewAt(box.getChildCount()-1);
            for(int i=0;i<turns.size();i++){
                Turn turn=turns.get(i);
                if(i<keep){
                    TextView words=(TextView)box.getChildAt(i).findViewWithTag("words");
                    if(!words.getText().toString().equals(turn.words()))words.setText(turn.words());
                    // A reused bubble follows the current width too (rotation, collapse / expand).
                    if(hasMaxWidth(turn.role()) && words.getMaxWidth()!=maxWidth)words.setMaxWidth(maxWidth);
                }else box.addView(bubble(turn,maxWidth,size,selectable));
            }
        }
        /** Caller and receptionist bubbles are width-capped; guidance and plain lines span the row. */
        static boolean hasMaxWidth(String role){return "代接".equals(role) || "来电".equals(role);}
        private View bubble(Turn turn,int maxWidth,float size,boolean selectable){
            LinearLayout holder=column();holder.setTag(turn.role());
            LinearLayout bubble=column();
            TextView tag,words=text(turn.words(),size,INK,false);words.setTag("words");words.setTextIsSelectable(selectable);
            words.setPadding(0,dp(5),0,0);
            LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-2,-2);lp.topMargin=dp(8);
            switch(turn.role()){
                case "代接" -> {
                    tag=badge("代接",TEAL,TEAL_SOFT);bubble.setBackground(round(TEAL_WASH,16,TEAL_SOFT));
                    holder.setGravity(Gravity.END);lp.leftMargin=dp(28);
                    words.setMaxWidth(maxWidth);
                }
                case "机主指导" -> {
                    tag=badge("机主指导",Color.WHITE,AMBER);bubble.setBackground(round(AMBER_SOFT,16,0xFFFCD34D));
                    lp=new LinearLayout.LayoutParams(-1,-2);lp.topMargin=dp(8);words.setTextColor(0xFF78350F);
                }
                case "来电" -> {
                    tag=badge("来电",Color.WHITE,0xFF334155);bubble.setBackground(round(SLATE_SOFT,16,LINE));
                    lp.rightMargin=dp(28);words.setMaxWidth(maxWidth);
                }
                default -> {
                    tag=null;bubble.setBackground(round(SLATE_SOFT,16,LINE));lp=new LinearLayout.LayoutParams(-1,-2);lp.topMargin=dp(8);
                }
            }
            bubble.setPadding(dp(12),dp(10),dp(12),dp(11));
            if(tag!=null){tag.setTextSize(11.5f);tag.setPadding(dp(8),dp(3),dp(8),dp(3));bubble.addView(tag,new LinearLayout.LayoutParams(-2,-2));}
            bubble.addView(words,new LinearLayout.LayoutParams(-2,-2));
            holder.addView(bubble,lp);
            return holder;
        }
    }

    /** Caption area with a capped height so the guide box below it never drifts off screen. */
    static final class CaptionScroll extends ScrollView {
        final int max;
        CaptionScroll(Context c,int max){super(c);this.max=max;}
        @Override protected void onMeasure(int w,int h){super.onMeasure(w,MeasureSpec.makeMeasureSpec(max,MeasureSpec.AT_MOST));}
        boolean atBottom(int slack){View c=getChildAt(0);return c==null || getScrollY()+getHeight()>=c.getHeight()-slack;}
        /** scrollTo (not fullScroll) so focus never moves away from a guide input below. */
        void toBottom(){post(()->{View c=getChildAt(0);if(c!=null)scrollTo(0,c.getHeight());});}
    }

    final Ui ui=new Ui(this);
    LinearLayout top,body,footer;
    ScrollView scroll;
    private boolean footerWanted;
    void showFooter(){footerWanted=true;footer.setVisibility(View.VISIBLE);}

    int dp(float value){return ui.dp(value);}

    @Override public void onCreate(Bundle state){
        super.onCreate(state);
        Window window=getWindow();
        window.setDecorFitsSystemWindows(false);
        LinearLayout root=new LinearLayout(this);root.setOrientation(LinearLayout.VERTICAL);root.setBackgroundColor(PAGE);
        top=new LinearLayout(this);top.setOrientation(LinearLayout.VERTICAL);top.setVisibility(View.GONE);
        top.setPadding(dp(20),dp(10),dp(16),dp(8));
        root.addView(top,new LinearLayout.LayoutParams(-1,-2));
        scroll=new ScrollView(this);scroll.setFillViewport(true);scroll.setClipToPadding(false);
        scroll.setVerticalScrollBarEnabled(false);scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        body=new LinearLayout(this);body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(16),dp(4),dp(16),dp(28));
        scroll.addView(body,new FrameLayout.LayoutParams(-1,-2));
        root.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        footer=new LinearLayout(this);footer.setOrientation(LinearLayout.VERTICAL);footer.setVisibility(View.GONE);
        footer.setPadding(dp(16),dp(10),dp(16),dp(12));
        GradientDrawable bar=new GradientDrawable();bar.setColor(CARD);footer.setBackground(bar);footer.setElevation(dp(8));
        root.addView(footer,new LinearLayout.LayoutParams(-1,-2));
        root.setOnApplyWindowInsetsListener((v,insets)->{
            android.graphics.Insets safe=insets.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout());
            android.graphics.Insets ime=insets.getInsets(WindowInsets.Type.ime());
            v.setPadding(safe.left,safe.top,safe.right,Math.max(safe.bottom,ime.bottom));
            // Keep the sticky footer out of the way while typing so the field stays visible.
            if(footerWanted)footer.setVisibility(ime.bottom>0?View.GONE:View.VISIBLE);
            return WindowInsets.CONSUMED;
        });
        setContentView(root);
        View decor=window.getDecorView();decor.setForceDarkAllowed(false);
        WindowInsetsController bars=window.getInsetsController();
        if(bars!=null){
            int light=WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS|WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            bars.setSystemBarsAppearance(light,light);
        }
    }

    // ---- drawables ---------------------------------------------------------------------------
    GradientDrawable round(int fill,float radius,int stroke){return ui.round(fill,radius,stroke);}
    Drawable pressable(Drawable content,float radius,int ripple){return ui.pressable(content,radius,ripple);}

    // ---- text --------------------------------------------------------------------------------
    TextView text(String value,float size,int color,boolean bold){return ui.text(value,size,color,bold);}
    TextView label(LinearLayout parent,String title,float size,int color,boolean bold){
        TextView v=text(title,size,color,bold);v.setPadding(0,dp(5),0,dp(5));parent.addView(v,wide());return v;
    }
    TextView fieldTitle(LinearLayout parent,String title){
        TextView v=text(title,13.5f,BODY,true);v.setPadding(0,dp(14),0,dp(7));parent.addView(v,wide());return v;
    }
    TextView note(LinearLayout parent,String value){
        TextView v=text(value,13,MUTED,false);v.setPadding(0,dp(6),0,0);parent.addView(v,wide());return v;
    }
    /** Rounded status strip used for live feedback; hidden while empty. */
    TextView statusStrip(LinearLayout parent){
        TextView v=text("",14,TEAL_DARK,false);v.setBackground(round(TEAL_WASH,12,TEAL_SOFT));
        v.setPadding(dp(12),dp(10),dp(12),dp(10));v.setVisibility(View.GONE);v.setTextIsSelectable(true);
        LinearLayout.LayoutParams lp=wide();lp.topMargin=dp(10);parent.addView(v,lp);return v;
    }
    void strip(TextView v,String value){v.setText(value);v.setVisibility(value==null || value.isEmpty()?View.GONE:View.VISIBLE);}

    // ---- layout ------------------------------------------------------------------------------
    static LinearLayout.LayoutParams wide(){return new LinearLayout.LayoutParams(-1,-2);}
    static LinearLayout.LayoutParams weight(float w){return new LinearLayout.LayoutParams(0,-2,w);}
    LinearLayout row(LinearLayout parent){
        LinearLayout r=ui.row();
        if(parent!=null)parent.addView(r,wide());
        return r;
    }
    LinearLayout column(){return ui.column();}
    View gap(LinearLayout parent,int size){
        View v=new View(this);parent.addView(v,new LinearLayout.LayoutParams(dp(size),dp(size)));return v;
    }
    View spacer(LinearLayout parent){View v=new View(this);parent.addView(v,new LinearLayout.LayoutParams(0,1,1));return v;}
    View divider(LinearLayout parent){
        View v=new View(this);v.setBackgroundColor(LINE);
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,Math.max(1,dp(1)));lp.topMargin=dp(14);lp.bottomMargin=dp(12);
        parent.addView(v,lp);return v;
    }
    LinearLayout card(LinearLayout parent){
        LinearLayout box=column();box.setBackground(round(CARD,20,LINE));
        box.setPadding(dp(18),dp(16),dp(18),dp(18));
        LinearLayout.LayoutParams lp=wide();lp.topMargin=dp(12);parent.addView(box,lp);return box;
    }
    LinearLayout section(String title){
        LinearLayout box=card(body);
        if(!title.isEmpty()){TextView t=text(title,17,INK,true);t.setPadding(0,0,0,dp(4));box.addView(t,wide());}
        return box;
    }
    /** Fixed top bar with an optional back arrow. */
    LinearLayout header(String title,boolean back){
        top.setVisibility(View.VISIBLE);
        LinearLayout r=row(top);
        if(back){
            TextView arrow=text("←",22,INK,true);arrow.setGravity(Gravity.CENTER);arrow.setContentDescription("返回");
            arrow.setBackground(pressable(round(CARD,22,LINE),22,0x220F172A));
            arrow.setOnClickListener(v->finish());
            r.addView(arrow,new LinearLayout.LayoutParams(dp(44),dp(44)));gap(r,12);
        }
        TextView t=text(title,back?21:27,INK,true);t.setSingleLine(true);t.setEllipsize(TextUtils.TruncateAt.END);
        r.addView(t,weight(1));
        return r;
    }

    // ---- buttons -----------------------------------------------------------------------------
    /** Button that fades while disabled instead of turning into a grey block. */
    static final class Pill extends Button {
        Pill(Context c){super(c);}
        @Override public void setEnabled(boolean enabled){super.setEnabled(enabled);setAlpha(enabled?1f:0.42f);}
    }
    Button button(LinearLayout parent,String title,Runnable action){return button(parent,title,Tone.TONAL,action);}
    Button button(LinearLayout parent,String title,Tone tone,Runnable action){
        Button b=ui.button(title,tone,action);
        if(parent!=null){
            LinearLayout.LayoutParams lp=wide();lp.topMargin=dp(10);parent.addView(b,lp);
        }
        return b;
    }
    void paint(Button b,Tone tone){ui.paint(b,tone);}
    /** Compact text-sized button for secondary actions inside a row. */
    Button small(LinearLayout parent,String title,Tone tone,Runnable action){
        Button b=ui.small(title,tone,action);
        if(parent!=null)parent.addView(b,new LinearLayout.LayoutParams(-2,-2));
        return b;
    }

    // ---- badges and chips --------------------------------------------------------------------
    TextView badge(LinearLayout parent,String value,int fg,int bg){
        TextView v=ui.badge(value,fg,bg);
        if(parent!=null)parent.addView(v,new LinearLayout.LayoutParams(-2,-2));
        return v;
    }
    void restyle(TextView v,String value,int fg,int bg){ui.restyle(v,value,fg,bg);}
    TextView chip(ViewGroup parent,String value,Runnable action){
        TextView v=ui.chip(value,action);
        if(parent!=null)parent.addView(v,new ViewGroup.LayoutParams(-2,-2));
        return v;
    }
    void chip(TextView v,boolean selected){ui.chip(v,selected);}

    /** Simple wrapping row for chips and status pills. */
    static final class Flow extends ViewGroup {
        final int gapX,gapY;
        Flow(Context c,int gapX,int gapY){super(c);this.gapX=gapX;this.gapY=gapY;}
        @Override protected void onMeasure(int widthSpec,int heightSpec){
            int max=MeasureSpec.getSize(widthSpec)-getPaddingLeft()-getPaddingRight();
            boolean bounded=MeasureSpec.getMode(widthSpec)!=MeasureSpec.UNSPECIFIED;
            int x=0,y=0,line=0,widest=0;
            for(int i=0;i<getChildCount();i++){
                View c=getChildAt(i);if(c.getVisibility()==GONE)continue;
                c.measure(MeasureSpec.makeMeasureSpec(Math.max(0,max),bounded?MeasureSpec.AT_MOST:MeasureSpec.UNSPECIFIED),
                        MeasureSpec.makeMeasureSpec(0,MeasureSpec.UNSPECIFIED));
                int w=c.getMeasuredWidth(),h=c.getMeasuredHeight();
                if(bounded && x>0 && x+w>max){x=0;y+=line+gapY;line=0;}
                x+=w+gapX;line=Math.max(line,h);widest=Math.max(widest,x-gapX);
            }
            int width=bounded?MeasureSpec.getSize(widthSpec):widest+getPaddingLeft()+getPaddingRight();
            setMeasuredDimension(width,y+line+getPaddingTop()+getPaddingBottom());
        }
        @Override protected void onLayout(boolean changed,int l,int t,int r,int b){
            int max=r-l-getPaddingLeft()-getPaddingRight(),x=0,y=0,line=0;
            for(int i=0;i<getChildCount();i++){
                View c=getChildAt(i);if(c.getVisibility()==GONE)continue;
                int w=c.getMeasuredWidth(),h=c.getMeasuredHeight();
                if(x>0 && x+w>max){x=0;y+=line+gapY;line=0;}
                c.layout(getPaddingLeft()+x,getPaddingTop()+y,getPaddingLeft()+x+w,getPaddingTop()+y+h);
                x+=w+gapX;line=Math.max(line,h);
            }
        }
    }
    Flow flow(LinearLayout parent,int gapX,int gapY){
        Flow f=new Flow(this,dp(gapX),dp(gapY));
        LinearLayout.LayoutParams lp=wide();lp.topMargin=dp(8);parent.addView(f,lp);return f;
    }

    // ---- segmented control -------------------------------------------------------------------
    interface Picked { void picked(int index); }
    final class Segments {
        final LinearLayout bar;
        final List<TextView> items=new ArrayList<>();
        int selected=-1;
        Segments(LinearLayout parent,String[] labels,int initial,Picked listener){
            bar=row(null);bar.setBackground(round(SLATE_SOFT,14,LINE));bar.setPadding(dp(4),dp(4),dp(4),dp(4));
            for(int i=0;i<labels.length;i++){
                final int index=i;
                TextView item=text(labels[i],14.5f,SLATE,true);item.setGravity(Gravity.CENTER);item.setSingleLine(true);
                item.setMinHeight(dp(40));item.setPadding(dp(8),dp(8),dp(8),dp(8));
                item.setOnClickListener(v->{if(index!=selected){select(index);listener.picked(index);}});
                bar.addView(item,new LinearLayout.LayoutParams(0,-2,1));items.add(item);
            }
            LinearLayout.LayoutParams lp=wide();lp.topMargin=dp(8);parent.addView(bar,lp);
            select(initial);
        }
        void select(int index){
            selected=index;
            for(int i=0;i<items.size();i++){
                TextView item=items.get(i);boolean on=i==index;item.setSelected(on);
                item.setTextColor(on?Color.WHITE:SLATE);
                item.setBackground(on?pressable(round(TEAL,11,0),11,0x40FFFFFF):pressable(round(0x00000000,11,0),11,0x220F766E));
            }
        }
    }

    // ---- inputs ------------------------------------------------------------------------------
    EditText input(LinearLayout parent,String hint,String value,int type){
        EditText e=ui.input(hint,value,type);
        if(parent!=null)parent.addView(e,wide());
        return e;
    }
    static void caretToEnd(EditText e){e.setSelection(e.getText().length());}
    static void hideKeyboard(View v){
        InputMethodManager imm=v.getContext().getSystemService(InputMethodManager.class);
        if(imm!=null)imm.hideSoftInputFromWindow(v.getWindowToken(),0);
    }

    Switch toggle(){
        Switch s=new Switch(this);s.setText("");s.setShowText(false);
        int[][] states={{android.R.attr.state_checked},{}};
        s.setThumbTintList(new ColorStateList(states,new int[]{TEAL,Color.WHITE}));
        s.setTrackTintList(new ColorStateList(states,new int[]{0xFF5EEAD4,0xFFCBD5E1}));
        s.setTrackTintMode(android.graphics.PorterDuff.Mode.SRC_IN);
        return s;
    }
    /** Title + subtitle on the left, a switch on the right. */
    Switch switchRow(LinearLayout parent,String title,String subtitle,TextView[] outSubtitle){
        LinearLayout r=row(parent);r.setPadding(0,dp(6),0,dp(6));
        LinearLayout c=column();
        TextView t=text(title,16.5f,INK,true);c.addView(t,wide());
        TextView s=text(subtitle,13,MUTED,false);s.setPadding(0,dp(5),0,0);c.addView(s,wide());
        if(outSubtitle!=null)outSubtitle[0]=s;
        r.addView(c,weight(1));gap(r,12);
        Switch sw=toggle();r.addView(sw,new LinearLayout.LayoutParams(-2,-2));
        r.setOnClickListener(v->sw.toggle());
        return sw;
    }

    // ---- captions ----------------------------------------------------------------------------
    /** One speaker turn parsed from the engines' "角色　内容" caption lines. */
    record Turn(String role,String words){}
    static List<Turn> turns(String captions){
        ArrayList<Turn> list=new ArrayList<>();
        if(captions==null || captions.isBlank())return list;
        for(String line:captions.split("\n",-1)){
            String role=null,words=line;
            for(String known:new String[]{"来电","代接","机主指导"}){
                if(line.startsWith(known+"　")){role=known;words=line.substring(known.length()+1);break;}
            }
            if(role==null && !list.isEmpty()){
                Turn last=list.remove(list.size()-1);list.add(new Turn(last.role(),last.words()+"\n"+line));
            }else if(role!=null || !line.isBlank())list.add(new Turn(role==null?"":role,words));
        }
        return list;
    }
    /** Full-screen caption bubbles: selectable text, up to 72% of the screen width. */
    void showTurns(LinearLayout box,List<Turn> turns){
        ui.showTurns(box,turns,(int)(getResources().getDisplayMetrics().widthPixels*0.72f),15.5f,true);
    }

    // ---- categories --------------------------------------------------------------------------
    static int[] categoryColors(String category){
        return switch(category){
            case "配送" -> new int[]{SKY,SKY_SOFT};
            case "熟人" -> new int[]{GREEN,GREEN_SOFT};
            case "骚扰","催收" -> new int[]{RED,RED_SOFT};
            default -> new int[]{SLATE,SLATE_SOFT};
        };
    }

    void message(String value){Toast.makeText(this,value,Toast.LENGTH_LONG).show();}
}
