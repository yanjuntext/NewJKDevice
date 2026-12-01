cmake_minimum_required(VERSION 3.18)
project(mp4v2 CXX)

# mp4v2 (TechSmith fork + H.265/HEVC patch) 静态库。
# 源文件列表与 mp4v2_src/Android.mk 保持一致，仅编译 Android/Linux 所需文件。

set(MP4V2_SOURCES
    src/3gp.cpp
    src/atom_ac3.cpp
    src/atom_amr.cpp
    src/atom_avc1.cpp
    src/atom_avcC.cpp
    src/atom_chpl.cpp
    src/atom_colr.cpp
    src/atom_d263.cpp
    src/atom_dac3.cpp
    src/atom_damr.cpp
    src/atom_dref.cpp
    src/atom_elst.cpp
    src/atom_enca.cpp
    src/atom_encv.cpp
    src/atom_free.cpp
    src/atom_ftyp.cpp
    src/atom_ftab.cpp
    src/atom_gmin.cpp
    src/atom_hdlr.cpp
    src/atom_hinf.cpp
    src/atom_hnti.cpp
    src/atom_href.cpp
    src/atom_mdat.cpp
    src/atom_mdhd.cpp
    src/atom_meta.cpp
    src/atom_mp4s.cpp
    src/atom_mp4v.cpp
    src/atom_mvhd.cpp
    src/atom_nmhd.cpp
    src/atom_ohdr.cpp
    src/atom_pasp.cpp
    src/atom_root.cpp
    src/atom_rtp.cpp
    src/atom_s263.cpp
    src/atom_sdp.cpp
    src/atom_sdtp.cpp
    src/atom_smi.cpp
    src/atom_sound.cpp
    src/atom_standard.cpp
    src/atom_stbl.cpp
    src/atom_stdp.cpp
    src/atom_stsc.cpp
    src/atom_stsd.cpp
    src/atom_stsz.cpp
    src/atom_stz2.cpp
    src/atom_text.cpp
    src/atom_tfhd.cpp
    src/atom_tkhd.cpp
    src/atom_treftype.cpp
    src/atom_trun.cpp
    src/atom_tx3g.cpp
    src/atom_udta.cpp
    src/atom_url.cpp
    src/atom_urn.cpp
    src/atom_uuid.cpp
    src/atom_video.cpp
    src/atom_vmhd.cpp
    src/cmeta.cpp
    src/descriptors.cpp
    src/exception.cpp
    src/isma.cpp
    src/log.cpp
    src/mp4.cpp
    src/mp4atom.cpp
    src/mp4container.cpp
    src/mp4descriptor.cpp
    src/mp4file.cpp
    src/mp4file_io.cpp
    src/mp4info.cpp
    src/mp4property.cpp
    src/mp4track.cpp
    src/mp4util.cpp
    src/ocidescriptors.cpp
    src/odcommands.cpp
    src/qosqualifiers.cpp
    src/rtphint.cpp
    src/text.cpp
    src/hevc.cpp
    src/bmff/typebmff.cpp
    src/itmf/type.cpp
    src/qtff/ColorParameterBox.cpp
    src/qtff/PictureAspectRatioBox.cpp
    src/qtff/coding.cpp
    libplatform/io/File.cpp
    libplatform/io/FileSystem.cpp
    libplatform/io/File_realtimestream.cpp
    libplatform/sys/error.cpp
    libplatform/time/time.cpp
    libplatform/io/File_posix.cpp
    libplatform/io/FileSystem_posix.cpp
    libplatform/number/random_posix.cpp
    libplatform/time/time_posix.cpp
    libutil/Utility.cpp
    libutil/crc.cpp
    libutil/other.cpp
)

add_library(mp4v2 STATIC ${MP4V2_SOURCES})

target_include_directories(mp4v2 PUBLIC
    ${CMAKE_CURRENT_SOURCE_DIR}/include
    ${CMAKE_CURRENT_SOURCE_DIR}/libutil
    ${CMAKE_CURRENT_SOURCE_DIR}/libplatform
    ${CMAKE_CURRENT_SOURCE_DIR}
)

target_compile_definitions(mp4v2 PRIVATE
    HAVE_SOCKLEN_T
    HAVE_STRUCT_IOVEC
)

target_compile_options(mp4v2 PRIVATE
    -O2
    -g0
    -fexceptions
    -fno-rtti
    -Wno-write-strings
)

# 库本身是静态库，对齐由最终链接它的 .so 决定；这里保留统一编译标准。
set_target_properties(mp4v2 PROPERTIES
    CXX_STANDARD 11
    CXX_STANDARD_REQUIRED ON
    POSITION_INDEPENDENT_CODE ON
)
