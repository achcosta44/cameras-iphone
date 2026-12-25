#!/bin/bash
# Monta o decodificador AMR (som do Portao pela nuvem) a partir do opencore-amr, licenca Apache 2.0.
# uso: amr.sh <sdk> <alvo> <pasta de saida> [completo]   ("completo" inclui o codificador, usado so no teste)
set -euo pipefail
VERSAO=3b67218fb8efb776bcd79e7445774e02d778321d
FONTE=../opencore-amr
[ -d "$FONTE" ] || git clone -q https://github.com/BelledonneCommunications/opencore-amr.git "$FONTE"
git -C "$FONTE" checkout -q "$VERSAO"

SAIDA="$(pwd)/$3"
BASE=opencore/codecs_v2/audio/gsm_amr
mkdir -p "$SAIDA/obj"
cd "$FONTE"

partes='DEC_SRC_DIR|COMMON_SRC_DIR'
opcoes=(-DDISABLE_AMRNB_ENCODER)
if [ "${4:-}" = completo ]; then
  partes="$partes|ENC_SRC_DIR"
  opcoes=()
fi
# a lista de arquivos e a do proprio projeto; as linhas com # sao os que ele deixa de fora
lista=$(grep -v '^#' amrnb/Makefile.am | grep -oE "\\\$\(($partes)\)/[a-z0-9_A-Z]+\.cpp" |
  sed -e "s#\$(DEC_SRC_DIR)#$BASE/amr_nb/dec/src#" -e "s#\$(ENC_SRC_DIR)#$BASE/amr_nb/enc/src#" \
      -e "s#\$(COMMON_SRC_DIR)#$BASE/amr_nb/common/src#")
export SDK="$1" ALVO="$2" SAIDA BASE OPCOES="${opcoes[*]:-}"
echo "amrnb/wrapper.cpp $lista" | tr ' ' '\n' | grep . | xargs -P 4 -n 1 bash -c '
  xcrun -sdk "$SDK" clang++ -c -O2 -w -target "$ALVO" $OPCOES -Ioscl -I"$BASE/amr_nb/dec/src" -I"$BASE/amr_nb/common/include" \
    -I"$BASE/amr_nb/dec/include" -I"$BASE/common/dec/include" -I"$BASE/amr_nb/enc/src" \
    -o "$SAIDA/obj/$(echo "$1" | tr / _).o" "$1"' _
xcrun -sdk "$1" libtool -static -no_warning_for_no_symbols -o "$SAIDA/libamrnb.a" "$SAIDA"/obj/*.o
rm -r "$SAIDA/obj"
