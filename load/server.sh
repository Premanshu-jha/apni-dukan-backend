# server.sh JAR PORT LOG [more settings]: the server as in production (pool 20, limits as they are), the outside world off or faked
jar=$1; port=$2; log=$3; shift 3
export DB_URL=jdbc:postgresql://127.0.0.1:5432/apnidukan DB_USER=clozest_app DB_PASSWORD=throwaway MIGRATE_ON_START=false REDIS_URL=redis://127.0.0.1:6379
export JWT_SECRET=$(cat /tmp/jwt) SMS_PROVIDER=log MAIL_ENABLED=false PORT=$port HOSTNAME=server-$port
export R2_ENDPOINT=http://127.0.0.1:9090 R2_BUCKET=private-files R2_ACCESS_KEY=made-up R2_SECRET_KEY=made-up-made-up R2_REGION=us-east-1
export RAZORPAY_KEY_ID=made-up RAZORPAY_KEY_SECRET=made-up RAZORPAY_PLAN_ID_START=made-up-1 RAZORPAY_PLAN_ID_GROW=made-up-2 RAZORPAY_PLAN_ID_PRO=made-up-3
export GOOGLE_ROUTES_KEY=made-up
nohup java -Xmx1g -jar "$jar" --app.razorpay.endpoint=http://127.0.0.1:9 --app.directions.google-url=http://127.0.0.1:8099/ "$@" > "$log" 2>&1 &
echo $! > /tmp/pid-$port
for i in $(seq 90); do curl -sf -o /dev/null http://127.0.0.1:$port/actuator/health && { echo "server on $port up after $i s"; exit 0; }; sleep 1; done
echo "server on $port did not start"; tail -30 "$log" | cut -c1-1500; exit 1
