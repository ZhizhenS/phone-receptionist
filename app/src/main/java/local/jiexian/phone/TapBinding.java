package local.jiexian.phone;

import android.view.MotionEvent;
import android.view.View;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Keep the DOWN target until Android dispatches its (possibly posted) click. */
final class TapBinding<T> {
    private final Supplier<T> displayed;
    private final Consumer<T> clicked;
    private T downTarget;
    private boolean touching;
    private final Runnable clear=this::cancel;

    TapBinding(Supplier<T> displayed,Consumer<T> clicked){
        this.displayed=displayed;this.clicked=clicked;
    }
    void bind(View view){
        view.setOnClickListener(v->click());
        view.setOnTouchListener((v,event)->{
            switch(event.getActionMasked()){
                case MotionEvent.ACTION_DOWN -> {
                    v.cancelPendingInputEvents();v.removeCallbacks(clear);down();
                }
                case MotionEvent.ACTION_UP -> {
                    up();
                    boolean handled=v.onTouchEvent(event);
                    v.post(clear);
                    return handled;
                }
                case MotionEvent.ACTION_CANCEL -> cancel();
            }
            return false;
        });
    }
    void down(){downTarget=displayed.get();touching=true;}
    void up(){touching=false;}
    boolean touching(){return touching;}
    void cancel(){touching=false;downTarget=null;}
    void click(){
        T target=downTarget!=null?downTarget:displayed.get(); // Keyboard / accessibility activation has no DOWN.
        cancel();
        if(target!=null)clicked.accept(target);
    }
}
