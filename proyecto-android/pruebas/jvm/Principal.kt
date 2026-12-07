fun main() {
    val total = mainDht() + mainInvitacion() + mainUdp() + mainTls() + mainChat() + mainDemux() + mainGestor() + mainQr() + mainAlmacen() + mainPar() + mainOffline() + mainArchivos() + mainRouter()
    println(if (total == 0) "\nTODAS LAS PRUEBAS OK" else "\nFALLOS TOTALES: $total")
    System.exit(if (total == 0) 0 else 1)
}
