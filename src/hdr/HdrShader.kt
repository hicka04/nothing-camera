package dev.hicka04.nothingcamera.hdr

internal const val HDR_VERTEX_SHADER = """
attribute vec4 aPosition;
attribute vec4 aTextureCoord;
uniform mat4 uTextureMatrix;
varying vec2 vTextureCoord;

void main() {
    gl_Position = aPosition;
    vTextureCoord = (uTextureMatrix * aTextureCoord).xy;
}
"""

/**
 * 露出を下げて撮った映像の暗部と中間調を持ち上げ、明部の階調を残すシェーダー。
 *
 * カーブは `y = g * x / (1 + (g - 1) * sqrt(x))`（x は線形の明るさ、g は下げた露出の倍率）。
 * 暗部は g 倍に持ち上がり、明るくなるほど倍率が 1 に近づくため、白飛びしない。
 * g = 1 のときは無変換になる。
 *
 * RGB の最大値から求めた倍率を 3 チャンネルに等しく掛け、色相と彩度の比率を保つ。
 */
internal const val HDR_FRAGMENT_SHADER = """
#extension GL_OES_EGL_image_external : require
precision highp float;
uniform samplerExternalOES uTexture;
uniform float uGain;
varying vec2 vTextureCoord;

vec3 toLinear(vec3 c) {
    return mix(c / 12.92, pow((c + 0.055) / 1.055, vec3(2.4)), step(0.04045, c));
}

vec3 toSrgb(vec3 c) {
    return mix(c * 12.92, 1.055 * pow(c, vec3(1.0 / 2.4)) - 0.055, step(0.0031308, c));
}

void main() {
    vec3 color = toLinear(texture2D(uTexture, vTextureCoord).rgb);
    float peak = max(max(color.r, color.g), color.b);
    float scale = uGain / (1.0 + (uGain - 1.0) * sqrt(peak));
    gl_FragColor = vec4(toSrgb(color * scale), 1.0);
}
"""
