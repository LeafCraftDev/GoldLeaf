package io.papermc.paper.network;

/**
 * Package-private cache-line padding hierarchy isolating {@link ConnectionPacketRing} producer and
 * consumer counters onto distinct 128-byte cache-line zones.
 */
final class ConnectionPacketRingPadding {

    private ConnectionPacketRingPadding() {
    }

    abstract static class Pad0 {
        long p00;
        long p01;
        long p02;
        long p03;
        long p04;
        long p05;
        long p06;
        long p07;
        long p08;
        long p09;
        long p10;
        long p11;
        long p12;
        long p13;
        long p14;
        long p15;
    }

    abstract static class ProducerFields extends Pad0 {
        long producerState;
    }

    abstract static class ProducerPad extends ProducerFields {
        long p20;
        long p21;
        long p22;
        long p23;
        long p24;
        long p25;
        long p26;
        long p27;
        long p28;
        long p29;
        long p30;
        long p31;
        long p32;
        long p33;
        long p34;
        long p35;
    }

    abstract static class ConsumerFields extends ProducerPad {
        long consumerIndex;
    }

    abstract static class ConsumerPad extends ConsumerFields {
        long p40;
        long p41;
        long p42;
        long p43;
        long p44;
        long p45;
        long p46;
        long p47;
        long p48;
        long p49;
        long p50;
        long p51;
        long p52;
        long p53;
        long p54;
        long p55;
    }
}
