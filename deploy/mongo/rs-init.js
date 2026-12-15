// Healthcheck + inicialización idempotente del replica set rs0 (A1, Sprint 2).
// Lo ejecuta el healthcheck del servicio `mongo` con el usuario root:
//   mongosh --quiet --norc -u $ROOT -p $PWD --authenticationDatabase admin /opt/condos/rs-init.js
// - Si el RS no está iniciado (NotYetInitialized), lo inicia con host "mongo:27017"
//   (nombre del servicio en la red de compose; es el que verán los drivers).
// - Sale con código 0 SOLO si este nodo es PRIMARY y acepta escrituras.
// Mientras corre el mongod temporal de initdb (sin --replSet) falla, y eso es lo esperado.
try {
  rs.status();
} catch (e) {
  if (e.codeName === 'NotYetInitialized' || e.code === 94) {
    const r = rs.initiate({ _id: 'rs0', members: [{ _id: 0, host: 'mongo:27017' }] });
    print('rs.initiate -> ' + JSON.stringify(r));
  } else {
    print('rs.status error: ' + (e.codeName || e.message));
    quit(1);
  }
}
if (!db.hello().isWritablePrimary) {
  print('rs0: todavía no es PRIMARY');
  quit(1);
}
