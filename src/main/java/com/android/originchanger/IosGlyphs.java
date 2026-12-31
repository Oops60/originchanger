package com.android.originchanger;

import android.graphics.Path;

/**
 * iOS 音量/喇叭图标的字体真轮廓（取自 MeloX 项目 ui/player/MeloXNowPlayingCoreControls.kt
 * 的 SpeakerLowInkPath / SpeakerHighInkPath，SF Pro `speaker.wave.2.fill` 的轮廓数据）。
 * 坐标已归一化：高度 = 1，y 向下，原点在各自墨迹 bbox 左上角。
 */
final class IosGlyphs {

    static final float LOW_ASPECT = 0.6752f;
    static final float HIGH_ASPECT = 1.5016f;

    private IosGlyphs() {
    }

    static Path lowPath() {
        Path p = new Path();
        p.moveTo(0.611f, 1.0f);
        p.quadTo(0.611f, 1.0f, 0.591f, 1.0f);
        p.quadTo(0.574f, 0.991f, 0.556f, 0.983f);
        p.quadTo(0.546f, 0.974f, 0.537f, 0.964f);
        p.lineTo(0.295f, 0.735f);
        p.quadTo(0.29f, 0.73f, 0.281f, 0.73f);
        p.lineTo(0.118f, 0.73f);
        p.quadTo(0.118f, 0.73f, 0.061f, 0.73f);
        p.quadTo(0.031f, 0.699f, 0.0f, 0.668f);
        p.quadTo(0.0f, 0.637f, 0.0f, 0.606f);
        p.lineTo(0.0f, 0.395f);
        p.quadTo(0.0f, 0.395f, 0.0f, 0.334f);
        p.quadTo(0.031f, 0.302f, 0.061f, 0.271f);
        p.quadTo(0.09f, 0.271f, 0.118f, 0.271f);
        p.lineTo(0.281f, 0.271f);
        p.quadTo(0.29f, 0.271f, 0.295f, 0.266f);
        p.lineTo(0.537f, 0.039f);
        p.quadTo(0.537f, 0.039f, 0.559f, 0.019f);
        p.quadTo(0.575f, 0.009f, 0.59f, 0.0f);
        p.quadTo(0.6f, 0.0f, 0.61f, 0.0f);
        p.quadTo(0.61f, 0.0f, 0.639f, 0.0f);
        p.quadTo(0.657f, 0.02f, 0.675f, 0.039f);
        p.quadTo(0.675f, 0.053f, 0.675f, 0.067f);
        p.lineTo(0.675f, 0.937f);
        p.quadTo(0.675f, 0.937f, 0.675f, 0.964f);
        p.quadTo(0.657f, 0.982f, 0.639f, 1.0f);
        p.quadTo(0.625f, 1.0f, 0.611f, 1.0f);
        p.close();
        return p;
    }

    static Path highPath() {
        Path p = new Path();
        // 喇叭体
        p.moveTo(0.579f, 0.975f);
        p.quadTo(0.579f, 0.975f, 0.56f, 0.975f);
        p.quadTo(0.543f, 0.967f, 0.527f, 0.959f);
        p.quadTo(0.518f, 0.95f, 0.508f, 0.941f);
        p.lineTo(0.28f, 0.724f);
        p.quadTo(0.274f, 0.719f, 0.266f, 0.719f);
        p.lineTo(0.112f, 0.719f);
        p.quadTo(0.112f, 0.719f, 0.058f, 0.719f);
        p.quadTo(0.029f, 0.69f, 0.0f, 0.66f);
        p.quadTo(0.0f, 0.631f, 0.0f, 0.601f);
        p.lineTo(0.0f, 0.402f);
        p.quadTo(0.0f, 0.402f, 0.0f, 0.344f);
        p.quadTo(0.029f, 0.314f, 0.058f, 0.284f);
        p.quadTo(0.085f, 0.284f, 0.112f, 0.284f);
        p.lineTo(0.266f, 0.284f);
        p.quadTo(0.274f, 0.284f, 0.28f, 0.279f);
        p.lineTo(0.508f, 0.065f);
        p.quadTo(0.508f, 0.065f, 0.529f, 0.045f);
        p.quadTo(0.544f, 0.036f, 0.559f, 0.028f);
        p.quadTo(0.568f, 0.028f, 0.578f, 0.028f);
        p.quadTo(0.578f, 0.028f, 0.605f, 0.028f);
        p.quadTo(0.622f, 0.046f, 0.639f, 0.065f);
        p.quadTo(0.639f, 0.078f, 0.639f, 0.091f);
        p.lineTo(0.639f, 0.914f);
        p.quadTo(0.639f, 0.914f, 0.639f, 0.94f);
        p.quadTo(0.623f, 0.957f, 0.606f, 0.975f);
        p.quadTo(0.592f, 0.975f, 0.579f, 0.975f);
        // 弧 1
        p.moveTo(0.831f, 0.729f);
        p.quadTo(0.831f, 0.729f, 0.815f, 0.718f);
        p.quadTo(0.813f, 0.7f, 0.811f, 0.683f);
        p.quadTo(0.817f, 0.674f, 0.823f, 0.665f);
        p.quadTo(0.823f, 0.665f, 0.846f, 0.633f);
        p.quadTo(0.859f, 0.59f, 0.872f, 0.547f);
        p.quadTo(0.872f, 0.524f, 0.872f, 0.501f);
        p.quadTo(0.872f, 0.501f, 0.872f, 0.454f);
        p.quadTo(0.859f, 0.411f, 0.847f, 0.368f);
        p.quadTo(0.835f, 0.352f, 0.823f, 0.336f);
        p.quadTo(0.823f, 0.336f, 0.81f, 0.319f);
        p.quadTo(0.813f, 0.301f, 0.815f, 0.283f);
        p.quadTo(0.823f, 0.277f, 0.831f, 0.272f);
        p.quadTo(0.831f, 0.272f, 0.845f, 0.262f);
        p.quadTo(0.862f, 0.265f, 0.878f, 0.269f);
        p.quadTo(0.884f, 0.276f, 0.889f, 0.284f);
        p.quadTo(0.889f, 0.284f, 0.92f, 0.325f);
        p.quadTo(0.938f, 0.382f, 0.955f, 0.439f);
        p.quadTo(0.955f, 0.47f, 0.955f, 0.501f);
        p.quadTo(0.955f, 0.501f, 0.955f, 0.562f);
        p.quadTo(0.938f, 0.619f, 0.92f, 0.676f);
        p.quadTo(0.905f, 0.696f, 0.889f, 0.717f);
        p.quadTo(0.889f, 0.717f, 0.878f, 0.732f);
        p.quadTo(0.862f, 0.735f, 0.845f, 0.738f);
        p.quadTo(0.838f, 0.734f, 0.831f, 0.729f);
        // 弧 2
        p.moveTo(1.03f, 0.869f);
        p.quadTo(1.03f, 0.869f, 1.016f, 0.859f);
        p.quadTo(1.014f, 0.842f, 1.012f, 0.825f);
        p.quadTo(1.017f, 0.817f, 1.023f, 0.809f);
        p.quadTo(1.023f, 0.809f, 1.066f, 0.746f);
        p.quadTo(1.091f, 0.666f, 1.115f, 0.586f);
        p.quadTo(1.115f, 0.543f, 1.115f, 0.501f);
        p.quadTo(1.115f, 0.501f, 1.115f, 0.415f);
        p.quadTo(1.091f, 0.335f, 1.067f, 0.255f);
        p.quadTo(1.045f, 0.223f, 1.023f, 0.192f);
        p.quadTo(1.023f, 0.192f, 1.011f, 0.176f);
        p.quadTo(1.013f, 0.159f, 1.016f, 0.142f);
        p.quadTo(1.023f, 0.137f, 1.03f, 0.132f);
        p.quadTo(1.03f, 0.132f, 1.045f, 0.121f);
        p.quadTo(1.062f, 0.125f, 1.079f, 0.128f);
        p.quadTo(1.084f, 0.136f, 1.089f, 0.143f);
        p.quadTo(1.089f, 0.143f, 1.141f, 0.213f);
        p.quadTo(1.17f, 0.307f, 1.198f, 0.401f);
        p.quadTo(1.198f, 0.451f, 1.198f, 0.501f);
        p.quadTo(1.198f, 0.501f, 1.198f, 0.6f);
        p.quadTo(1.17f, 0.693f, 1.141f, 0.787f);
        p.quadTo(1.115f, 0.822f, 1.089f, 0.858f);
        p.quadTo(1.089f, 0.858f, 1.079f, 0.873f);
        p.quadTo(1.062f, 0.876f, 1.045f, 0.879f);
        p.quadTo(1.038f, 0.874f, 1.03f, 0.869f);
        // 弧 3
        p.moveTo(1.28f, 0.987f);
        p.quadTo(1.28f, 0.987f, 1.261f, 0.974f);
        p.quadTo(1.258f, 0.951f, 1.255f, 0.929f);
        p.quadTo(1.262f, 0.918f, 1.27f, 0.907f);
        p.quadTo(1.27f, 0.907f, 1.327f, 0.824f);
        p.quadTo(1.359f, 0.719f, 1.392f, 0.614f);
        p.quadTo(1.392f, 0.557f, 1.392f, 0.5f);
        p.quadTo(1.392f, 0.5f, 1.392f, 0.387f);
        p.quadTo(1.36f, 0.281f, 1.328f, 0.176f);
        p.quadTo(1.299f, 0.135f, 1.27f, 0.094f);
        p.quadTo(1.27f, 0.094f, 1.254f, 0.072f);
        p.quadTo(1.257f, 0.049f, 1.261f, 0.027f);
        p.quadTo(1.27f, 0.02f, 1.28f, 0.013f);
        p.quadTo(1.28f, 0.013f, 1.3f, 0.0f);
        p.quadTo(1.322f, 0.004f, 1.344f, 0.009f);
        p.quadTo(1.351f, 0.019f, 1.358f, 0.029f);
        p.quadTo(1.358f, 0.029f, 1.426f, 0.121f);
        p.quadTo(1.464f, 0.245f, 1.502f, 0.369f);
        p.quadTo(1.502f, 0.435f, 1.502f, 0.5f);
        p.quadTo(1.502f, 0.5f, 1.502f, 0.631f);
        p.quadTo(1.464f, 0.755f, 1.426f, 0.878f);
        p.quadTo(1.392f, 0.925f, 1.358f, 0.972f);
        p.quadTo(1.358f, 0.972f, 1.344f, 0.992f);
        p.quadTo(1.322f, 0.996f, 1.3f, 1.0f);
        p.quadTo(1.29f, 0.994f, 1.28f, 0.987f);
        p.close();
        return p;
    }
}
