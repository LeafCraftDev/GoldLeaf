FROM gcr.io/oss-fuzz-base/base-builder
RUN apt-get update && apt-get install -y --no-install-recommends make pkg-config
RUN git clone --depth 1 https://github.com/LeafCraftDev/GoldLeaf.git goldleaf
WORKDIR $SRC/goldleaf
COPY build.sh $SRC/
