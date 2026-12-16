package android.view;
public final class SurfaceControl {
    private final String mName;
    private final int id;
    public SurfaceControl(int id, String name) { this.id=id; mName=name; }
    public int getLayerId() { return id; }
    public boolean isValid() { return true; }
    public static final class Transaction {
        public int writes, clears, lastId;
        public float width;
        public Transaction setStretchEffect(SurfaceControl sc, float w, float h, float x, float y,
                float mx, float my, float l, float t, float r, float b) {
            lastId=sc.id;
            width=w;
            if (w==0 && h==0 && x==0 && y==0) clears++;
            else if (w>1 && h>1 && mx!=0 && my!=0 && Math.abs(x)>=2 && y>=2) writes++;
            return this;
        }
    }
}
