#!/bin/bash
# Monta o decodificador AMR (som do Portao) para a janela do computador, a partir do opencore-amr, licenca Apache 2.0.
# uso: amr.sh <arquivo de saida .wasm>   (precisa do emscripten)
set -euo pipefail
VERSAO=3b67218fb8efb776bcd79e7445774e02d778321d
SAIDA="$(realpath -m "$1")"
FONTE="$(mktemp -d)"
git clone -q https://github.com/BelledonneCommunications/opencore-amr.git "$FONTE"
cd "$FONTE"
git checkout -q "$VERSAO"
BASE=opencore/codecs_v2/audio/gsm_amr
# a lista de arquivos e a do proprio projeto; as linhas com # sao os que ele deixa de fora
lista=$(grep -v '^#' amrnb/Makefile.am | grep -oE '\$\((DEC_SRC_DIR|COMMON_SRC_DIR)\)/[a-z0-9_A-Z]+\.cpp' |
  sed -e "s#\$(DEC_SRC_DIR)#$BASE/amr_nb/dec/src#" -e "s#\$(COMMON_SRC_DIR)#$BASE/amr_nb/common/src#")
em++ -O2 -w -std=c++14 -DDISABLE_AMRNB_ENCODER -Ioscl -I"$BASE/amr_nb/dec/src" -I"$BASE/amr_nb/common/include" -I"$BASE/amr_nb/dec/include" \
  -I"$BASE/common/dec/include" -I"$BASE/amr_nb/enc/src" amrnb/wrapper.cpp $lista \
  --no-entry -sSTANDALONE_WASM -sEXPORTED_FUNCTIONS=_Decoder_Interface_init,_Decoder_Interface_Decode,_malloc -o "$SAIDA"
ls -l "$SAIDA"
