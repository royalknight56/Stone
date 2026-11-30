package com.trebledot.stone.probe;

public final class ArtSmoke {
    public static void main(String[] args) throws InterruptedException {
        int[] result = new int[1];
        Thread thread = new Thread(() -> result[0] = 6 * 7);
        thread.start();
        thread.join();
        if (result[0] != 42) {
            throw new AssertionError(result[0]);
        }
        System.out.println("Stone ART DEX smoke result: " + result[0]);
    }
}
