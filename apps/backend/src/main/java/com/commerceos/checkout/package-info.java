@org.springframework.modulith.ApplicationModule(
        id = "checkout",
        displayName = "Checkout",
        allowedDependencies = {
            "catalog :: application",
            "catalog :: domain",
            "inventory :: application",
            "customers :: application",
            "tenancy :: application",
            "orders",
            "payments",
            "fulfilment",
            "shared :: *"
        })
package com.commerceos.checkout;
