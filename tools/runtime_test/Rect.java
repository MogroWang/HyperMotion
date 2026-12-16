package android.graphics;
public final class Rect {
    public int left, top, right, bottom;
    public Rect(int l,int t,int r,int b) { left=l; top=t; right=r; bottom=b; }
    public Rect(Rect r) { this(r.left,r.top,r.right,r.bottom); }
    public int width() { return right-left; }
    public int height() { return bottom-top; }
    public boolean isEmpty() { return width()<=0 || height()<=0; }
    public void offset(int x,int y) { left+=x; right+=x; top+=y; bottom+=y; }
}
