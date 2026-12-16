package com.mws.hypermotion.rt;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.view.SurfaceControl;
import android.view.SurfaceControl.Transaction;

class Prefs {
    float speed() { return 1; }
    float velocityGain() { return 1; }
    float effectiveExtraResponse() { return .28f; }
}
class HLog {
    static void e(String m, Throwable t) { throw new AssertionError(m,t); }
    static void w(String m) { throw new AssertionError(m); }
    static void i(String m) {}
    static void v(String m) {}
}
public class RuntimeTest {
    public static void main(String[] args) {
        LayerWatch w=new LayerWatch();
        w.setViewport(1080,2400,48);
        w.setGenie(true); w.setShapeProcess(true);
        SurfaceControl leash=new SurfaceControl(10,"animation-leash");
        SurfaceControl app=new SurfaceControl(11,"com.example.app/.MainActivity");
        Transaction tx=new Transaction();
        w.onReparent(tx,app,new SurfaceControl(10,"animation-leash"),0);
        LayerWatch.Target target=new LayerWatch.Target();
        long id=Sf.layerId(leash), now=1_000_000_000L;
        target.set(id,leash,tx);
        w.onTouchDown(0,2300); w.onTouchMove(0,1500,-400);
        Matrix m=new Matrix();
        m.setValues(new float[]{.6f,0,80,0,.6f,640,0,0,1});
        for(int i=0;i<2;i++) {
            w.onMatrix(id,m,new float[9],now,0);
            w.applyShape(target,now,0);
            now+=10_000_000;
        }
        assert tx.writes==1 && tx.lastId==11 : "matrix scratch or alias mismatch";
        w.onReparent(tx,app,null,now);
        assert tx.clears==1 && tx.lastId==11 : "stale child";
        id=Sf.layerId(app); target.set(id,app,tx);
        for(int i=0;i<6;i++) {
            w.onCrop(id,new Rect(100+i*4,300,800,1800),now);
            w.applyShape(target,now,0);
            now+=10_000_000;
        }
        assert tx.width==680 : "layer-local crop";
        w.frame(500_000_000L,now+90_000_000L);
        w.frame(510_000_000L,now+100_000_000L);
        assert w.offset().dx()>0 : "wrong clock";
        assert w.patchPosition(target,0,0)==null : "crop offset applied twice";
        assert w.patchCrop(target,new Rect(120,300,800,1800)).left>120;
        w.onCrop(id,null,now); w.applyShape(target,now,0);
        assert tx.clears==2 : "crop reset";
        int writes=tx.writes;
        SurfaceControl home=new SurfaceControl(12,"com.miui.home/.Launcher");
        id=Sf.layerId(home); target.set(id,home,tx);
        for(int i=0;i<3;i++) {
            w.onMatrix(id,m,new float[9],now+i*10_000_000,0);
            w.applyShape(target,now,0);
        }
        assert writes==tx.writes : "desktop was warped";
        w.onScale(id,.7f,.7f,now,0);
        w.onMatrix4(id,.8f,0,0,.8f,now+1,0);
        assert w.activityLine().contains("矩阵 6 位置 0 缩放 1") : w.activityLine();
        System.out.println("Runtime: matrix, aliases, reparent, crop, clock and desktop passed");
    }
}
