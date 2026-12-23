package android.graphics;
import java.util.*;
public class Bitmap {
 public static class Config {public static final Config RGB_565=new Config();}
 public final int w,h;public final String path;public int recycleCount;
 public Bitmap(String p,int w,int h){path=p;this.w=w;this.h=h;}
 public int getWidth(){if(isRecycled())throw new AssertionError("recycled getWidth");return w;}
 public int getHeight(){if(isRecycled())throw new AssertionError("recycled getHeight");return h;}
 public boolean isRecycled(){return recycleCount>0;}
 public void recycle(){if(++recycleCount>1)throw new AssertionError("double recycle "+path);}
}