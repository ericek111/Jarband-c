open module Jarband {
	requires java.desktop;
	requires jdk.incubator.vector;
	requires JSoapy;

	// LWJGL for GPU-accelerated waterfall rendering
	requires org.lwjgl;
	requires org.lwjgl.opengl;
	requires lwjgl3.awt;
	// lwjgl3-awt for Swing/AWT integration
}