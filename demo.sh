#!/bin/sh
# Creates a small Spring shop with nine agent branches. Every branch is correct alone and git merges them all.
set -e
here=$(cd "$(dirname "$0")" && pwd)
d="${1:-$here/demo-shop}"
[ -e "$d" ] && { echo "$d already exists; remove it or pass another directory"; exit 2; }
mkdir -p "$d" && cd "$d"
git init -q -b main .
git config user.name demo; git config user.email demo@example.com; git config commit.gpgsign false
P=src/main/java/shop; M=src/main/resources/db/migration
mkdir -p $P/order $P/pay $P/web $M
cat > $P/ShopApplication.java <<'J'
package shop;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ShopApplication {
    public static void main(String[] args) { SpringApplication.run(ShopApplication.class, args); }
}
J
cat > $P/order/Order.java <<'J'
package shop.order;

public record Order(long id, String item, int amount, String status) {}
J
cat > $P/order/OrderService.java <<'J'
package shop.order;

import org.springframework.stereotype.Service;
import shop.pay.PayGateway;

@Service
public class OrderService {
    private final PayGateway kakaoPayGateway;

    public OrderService(PayGateway kakaoPayGateway) { this.kakaoPayGateway = kakaoPayGateway; }

    public Order find(long id) { return new Order(id, "book", 12000, "PAID"); }

    public String pay(Order order) { return kakaoPayGateway.charge(order.amount()); }
}
J
cat > $P/pay/PayGateway.java <<'J'
package shop.pay;

public interface PayGateway { String charge(int amount); }
J
cat > $P/pay/KakaoPayGateway.java <<'J'
package shop.pay;

import org.springframework.stereotype.Component;

@Component
public class KakaoPayGateway implements PayGateway {
    @Override public String charge(int amount) { return "kakao:" + amount; }
}
J
cat > $P/web/HealthController.java <<'J'
package shop.web;

import org.springframework.web.bind.annotation.*;

@RestController
public class HealthController {
    @GetMapping("/health") public String health() { return "ok"; }
}
J
echo "create table orders(id bigint primary key);" > $M/V6__orders.sql
echo "# shop" > README.md
git add -A; git commit -qm "shop"

branch() { git checkout -q -b "$1" main; }
save() { git add -A; git commit -qm "$1"; }

branch agent/coupons
echo "create table coupons(id bigint primary key);" > $M/V7__coupons.sql; save "add coupons"

branch agent/refunds
echo "create table refunds(id bigint primary key);" > $M/V7__refunds.sql; save "add refunds"

branch agent/typed-order-id
cat > $P/order/OrderId.java <<'J'
package shop.order;

public record OrderId(long value) {}
J
sed -i.bak 's/Order find(long id) { return new Order(id,/Order findById(OrderId id) { return new Order(id.value(),/' $P/order/OrderService.java; rm $P/order/*.bak
save "use typed order ids"

branch agent/invoices
cat > $P/order/InvoiceService.java <<'J'
package shop.order;

import org.springframework.stereotype.Service;

@Service
public class InvoiceService {
    private final OrderService orders;

    public InvoiceService(OrderService orders) { this.orders = orders; }

    public String invoice(long id) { return "invoice for " + orders.find(id).item(); }
}
J
save "add invoices"

branch agent/toss-pay
cat > $P/pay/TossPayGateway.java <<'J'
package shop.pay;

import org.springframework.stereotype.Component;

@Component
public class TossPayGateway implements PayGateway {
    @Override public String charge(int amount) { return "toss:" + amount; }
}
J
save "add toss pay"

branch agent/subscriptions
cat > $P/pay/SubscriptionService.java <<'J'
package shop.pay;

import org.springframework.stereotype.Service;

@Service
public class SubscriptionService {
    private final PayGateway gateway;

    public SubscriptionService(PayGateway gateway) { this.gateway = gateway; }

    public String renew() { return gateway.charge(9900); }
}
J
save "add subscriptions"

branch agent/order-status
cat > $P/web/OrderStatusController.java <<'J'
package shop.web;

import org.springframework.web.bind.annotation.*;
import shop.order.OrderService;

@RestController
@RequestMapping("/orders")
public class OrderStatusController {
    private final OrderService orders;

    public OrderStatusController(OrderService orders) { this.orders = orders; }

    @GetMapping("/{id}/status") public String status(@PathVariable long id) { return "PAID"; }
}
J
save "add order status"

branch agent/tracking
cat > $P/web/TrackingController.java <<'J'
package shop.web;

import org.springframework.web.bind.annotation.*;

@RestController
public class TrackingController {
    @GetMapping("/orders/{orderId}/status") public String track(@PathVariable long orderId) { return "SHIPPED"; }
}
J
save "add tracking"

branch agent/docs
echo "Run ShopApplication." >> README.md; save "document how to run"
git checkout -q main
echo "created $d"
