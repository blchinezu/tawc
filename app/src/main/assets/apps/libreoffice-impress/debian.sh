# LibreOffice Impress with the GTK 3 interface; launchers of the parts not picked stay hidden.
. ../_libreoffice/parts.sh
packages=(libreoffice-impress libreoffice-gtk3)
tawc_lo_install impress "${packages[@]}"
