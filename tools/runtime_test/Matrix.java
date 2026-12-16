package android.graphics;
public final class Matrix {
    private final float[] data = new float[9];
    public void getValues(float[] out) { System.arraycopy(data, 0, out, 0, 9); }
    public void setValues(float[] in) { System.arraycopy(in, 0, data, 0, 9); }
}
