package com.fish.lumixhub;

import android.media.MediaFormat;
import android.media.MediaMuxer;

/** 导出使用未旋转的编码画布；片段的显示方向由合成矩阵和最终 MP4 方向标记负责。 */
final class VideoExportOrientation {
    private VideoExportOrientation() { }

    /** MediaCodec 输出到 Surface 时会应用 KEY_ROTATION，SurfaceTexture 的矩阵也会包含它。
     * 仅去掉旋转提示，保留解码配置、色彩、裁切等键，不改提取器返回的原始格式。 */
    static MediaFormat codedFrames(MediaFormat track) {
        if (!track.containsKey(MediaFormat.KEY_ROTATION)) return track;
        MediaFormat decoder = new MediaFormat(track);
        decoder.removeKey(MediaFormat.KEY_ROTATION);
        return decoder;
    }

    /** MP4 只写一次方向；写入失败不能当作导出成功，否则画面会横过来。 */
    static void write(MediaMuxer muxer, int degrees) {
        int rotation = VideoEditModel.normDeg(degrees);
        if (rotation != 0) muxer.setOrientationHint(rotation);
    }
}
