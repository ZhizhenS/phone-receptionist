package local.jiexian.phone;

import android.os.SystemClock;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

final class ChipRow {
    record Choice(String callId,QuickChips.Chip chip){}
    private final List<TextView> views=new ArrayList<>(3);
    private final List<TapBinding<Choice>> taps=new ArrayList<>(3);
    private List<QuickChips.Chip> shown=List.of();
    private String callId="";
    private long swapped;
    private final Runnable retry;

    ChipRow(Runnable retry){this.retry=retry;}
    void bind(TextView view,Consumer<Choice> send){
        var tap=new TapBinding<>(()->(Choice)view.getTag(),send);
        tap.bind(view);views.add(view);taps.add(tap);
    }
    void render(String id,List<QuickChips.Chip> next,boolean enabled){
        for(int i=0;i<views.size();i++){
            TextView view=views.get(i);
            if(view.isEnabled()==enabled)continue;
            if(!enabled){view.cancelPendingInputEvents();taps.get(i).cancel();}
            view.setEnabled(enabled);view.setAlpha(enabled?1f:0.45f);
        }
        if(id.equals(callId) && next.equals(shown))return;
        LineAccess.main.removeCallbacks(retry);
        boolean touching=taps.stream().anyMatch(TapBinding::touching);
        long now=SystemClock.uptimeMillis();
        if(!shown.isEmpty() && id.equals(callId) && !CallOverlay.chipSwapAllowed(touching,now,swapped)){
            LineAccess.main.postDelayed(retry,touching?150:swapped+CallOverlay.CHIP_HOLD_MS-now);
            return;
        }
        callId=id;shown=next;swapped=now;
        for(int i=0;i<views.size();i++){
            var chip=next.get(i);
            var view=views.get(i);
            view.setText(chip.label());
            view.setContentDescription("一键发送："+chip.label());
            view.setTag(new Choice(id,chip));
        }
    }
}
