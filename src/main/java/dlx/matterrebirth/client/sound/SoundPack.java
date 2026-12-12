package dlx.matterrebirth.client.sound;

/** Готовые звуки машины: моно, 44100 Гц, уже в своих уровнях (MachineSoundAssets). */
public final class SoundPack {
    final float[] hum, laser, rollback, upEcho, downEcho;

    SoundPack(float[] hum, float[] laser, float[] rollback, float[] upEcho, float[] downEcho) {
        this.hum = hum;
        this.laser = laser;
        this.rollback = rollback;
        this.upEcho = upEcho;
        this.downEcho = downEcho;
    }
}
