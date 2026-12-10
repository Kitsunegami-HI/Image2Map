package space.essem.image2map.renderer;

public record MapCanvas(int width, int height, byte[] data) {
    public MapCanvas(int width, int height) {
        this(width, height, new byte[width * height]);
    }

    public byte getRaw(int x, int y) {
        return this.data[x + y * this.width];
    }

    public void setRaw(int x, int y, byte value) {
        this.data[x + y * this.width] = value;
    }
}
