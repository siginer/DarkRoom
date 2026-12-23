package com.fish.lumixhdr;

import android.graphics.Bitmap;
import java.io.File;
import java.io.IOException;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** 不写中间 JPEG 的包围曝光工程。外部移动、更换或删除源图时明确失败。 */
public final class HdrRecipe {
    private final String[] paths;
    /** 与基准帧、组内传图顺序无关，移动或改写源片才会改变。 */
    private static String identity(String[] paths, long[] lengths, long[] times, int orientation) {
        try {
            java.util.TreeSet<String> names=new java.util.TreeSet<String>();
            for(int i=0;i<paths.length;i++)names.add(paths[i]+"|"+lengths[i]+"|"+times[i]);
            java.security.MessageDigest sha=java.security.MessageDigest.getInstance("SHA-256");
            sha.update(("orientation="+orientation+";").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            for(String name:names)sha.update((name+";").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            byte[] digest=sha.digest();StringBuilder hex=new StringBuilder();
            for(int i=0;i<12;i++)hex.append(String.format("%02x",digest[i]&255));
            return hex.toString();
        } catch(java.security.NoSuchAlgorithmException impossible) {throw new IllegalStateException(impossible);}
    }
    private final long[] lengths, times;
    private final int orientation,ref;
    private final double curve,sharpen,anchor,detail;
    private final int quality,ghost;
    private final boolean rotation;
    public final String key;
    public final File reference;

    public HdrRecipe(List<Rw2Exif> group,HdrState state) {
        if(group==null || group.size()<2 || group.size()>16) throw new IllegalArgumentException("请选择 2–16 张同组照片");
        int n=group.size();paths=new String[n];lengths=new long[n];times=new long[n];
        for(int i=0;i<n;i++) {
            File f=new File(group.get(i).path);paths[i]=f.getAbsolutePath();lengths[i]=f.length();times[i]=f.lastModified();
        }
        ref=state.reference(group);reference=new File(paths[ref]);orientation=group.get(0).orientation;
        curve=state.getSCurve();sharpen=state.getUnsharp();anchor=state.getAnchorLow();detail=state.getDetailStrength();
        quality=state.getQuality();ghost=state.getGhost();rotation=state.getRotation();key=identity(paths,lengths,times,orientation);
    }
    private HdrRecipe(JSONObject in) throws Exception {
        JSONArray frames=in.getJSONArray("frames");int n=frames.length();
        if(n<2 || n>16)throw new IOException("HDR 源片数无效");
        paths=new String[n];lengths=new long[n];times=new long[n];
        for(int i=0;i<n;i++) {JSONArray f=frames.getJSONArray(i);paths[i]=f.getString(0);lengths[i]=f.getLong(1);times[i]=f.getLong(2);}
        orientation=in.getInt("orientation");ref=in.getInt("ref");
        if(ref<0 || ref>=n)throw new IOException("HDR 基准帧无效"); reference=new File(paths[ref]);
        curve=in.getDouble("curve");sharpen=in.getDouble("sharp");anchor=in.getDouble("anchor");detail=in.getDouble("detail");
        quality=Math.max(0,Math.min(2,in.optInt("quality",0)));ghost=Math.max(0,Math.min(3,in.optInt("ghost",2)));
        rotation=in.optBoolean("rotation",false);key=in.getString("key");
        if(!key.matches("[0-9a-f]{16,32}") || !key.equals(identity(paths,lengths,times,orientation)))throw new IOException("HDR 工程源片不匹配");
    }
    public static HdrRecipe fromJson(String json) throws Exception {return new HdrRecipe(new JSONObject(json));}
    public String json() throws Exception {
        JSONObject out=new JSONObject();JSONArray files=new JSONArray();
        for(int i=0;i<paths.length;i++)files.put(new JSONArray().put(paths[i]).put(lengths[i]).put(times[i]));
        out.put("frames",files).put("orientation",orientation).put("ref",ref).put("curve",curve).put("sharp",sharpen)
                .put("anchor",anchor).put("detail",detail).put("quality",quality).put("ghost",ghost).put("rotation",rotation).put("key",key);
        return out.toString();
    }
    public Bitmap render(boolean preview) throws Exception {
        for(int i=0;i<paths.length;i++) {
            File f=new File(paths[i]);
            if(!f.isFile() || lengths[i]<=0 || f.length()!=lengths[i] || f.lastModified()!=times[i])
                throw new IOException("HDR 源片已移动或改变："+f.getName());
        }
        FullResMerger.Options options=new FullResMerger.Options();options.preview=preview;options.quality=quality;options.ghost=ghost;options.rotation=rotation;
        Bitmap result=FullResMerger.merge(paths,orientation,preview?1600:0,curve,sharpen,anchor,detail,ref,true,null,null,null,null,options);
        if(result==null)throw new IOException("无法融合 HDR 源片");return result;
    }
}
