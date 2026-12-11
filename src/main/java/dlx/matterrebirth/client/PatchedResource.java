package dlx.matterrebirth.client;

import net.minecraft.client.resources.IResource;
import net.minecraft.client.resources.data.IMetadataSection;
import net.minecraft.util.ResourceLocation;

import javax.annotation.Nullable;
import java.io.ByteArrayInputStream;
import java.io.InputStream;

/** Ресурс с изменённой картинкой и анимацией (метаданными) исходной текстуры IC2 (значок нейрошлема). */
final class PatchedResource implements IResource {
    private final IResource source;
    private final byte[] png;

    PatchedResource(IResource source, byte[] png) {
        this.source = source;
        this.png = png;
    }

    @Override
    public ResourceLocation getResourceLocation() {
        return source.getResourceLocation();
    }

    @Override
    public InputStream getInputStream() {
        return new ByteArrayInputStream(png);
    }

    @Override
    public boolean hasMetadata() {
        return source.hasMetadata();
    }

    @Nullable
    @Override
    public <T extends IMetadataSection> T getMetadata(String sectionName) {
        return source.getMetadata(sectionName);
    }

    @Override
    public String getResourcePackName() {
        return source.getResourcePackName();
    }

    @Override
    public void close() {
    }
}
