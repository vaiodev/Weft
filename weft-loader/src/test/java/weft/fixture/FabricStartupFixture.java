package weft.fixture;

import net.fabricmc.api.ClientModInitializer;

public final class FabricStartupFixture implements ClientModInitializer {
    @Override public void onInitializeClient() {
        System.out.println("legacy fixture: client");
    }

    public static void fail() {
        throw new IllegalStateException("deliberate Fabric preLaunch failure");
    }

    public static void finish() {
        System.out.println("Fabric fixture: second preLaunch still called");
    }
}
