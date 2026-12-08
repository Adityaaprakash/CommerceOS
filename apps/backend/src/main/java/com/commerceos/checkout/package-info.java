@org.springframework.modulith.ApplicationModule(
        id = "checkout",
        displayName = "Checkout",
        allowedDependencies = {
            "catalog :: application",
            "catalog :: domain",
            "inventory :: application",
            "customers :: application",
            "tenancy :: application",
            "orders :: application",
            "orders :: domain",
            "payments :: application",
            "payments :: domain",
            "fulfilment",
            "shared :: *"
        })
package com.commerceos.checkout;
