@org.springframework.modulith.ApplicationModule(
        id = "checkout",
        displayName = "Checkout",
        allowedDependencies = {
            "catalog",
            "inventory",
            "customers",
            "tenancy",
            "orders",
            "payments",
            "fulfilment",
            "shared :: *"
        })
package com.commerceos.checkout;
